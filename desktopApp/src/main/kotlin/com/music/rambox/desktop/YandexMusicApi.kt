package com.music.rambox.desktop

import com.music.rambox.data.lyrics.LyricLine
import com.music.rambox.data.model.ArtistRef
import com.music.rambox.data.model.BrowseItem
import com.music.rambox.data.model.BrowseType
import com.music.rambox.data.model.HomeFeed
import com.music.rambox.data.model.HomeShelf
import com.music.rambox.data.model.LibraryPage
import com.music.rambox.data.model.MoodGenre
import com.music.rambox.data.model.MoodGenreSection
import com.music.rambox.data.model.PlaylistPrivacy
import com.music.rambox.data.model.SearchFilter
import com.music.rambox.data.model.SearchResult
import com.music.rambox.data.model.ShelfItem
import com.music.rambox.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal data class YandexAccount(val uid: String, val name: String)
internal data class YandexLyrics(val format: String, val lines: List<LyricLine>)
internal data class DesktopWaveStation(
    val title: String,
    val subtitle: String,
    val stationId: String,
    val imageUrl: String? = null,
)
internal data class DesktopWaveBatch(val tracks: List<Song>, val batchId: String?)

/**
 * The one catalogue and audio provider used by LUMEN Desktop.
 *
 * Credentials are kept in the current OS user's protected store (DPAPI on Windows,
 * Secret Service on Linux). No token is written to the source tree or a plain-text
 * preferences value. The API is unofficial and can change independently of LUMEN.
 */
internal object YandexMusicApi {
    private const val API = "https://api.music.yandex.net"
    private const val TOKEN_KEY = "lumen_yandex_oauth_dpapi_v1"
    private const val ACCOUNT_NAME_KEY = "lumen_yandex_account_name"
    private const val APP_ID = "lumen-desktop"
    private const val USER_AGENT = "LUMEN-Desktop/0.1"
    private const val LYRICS_HMAC_KEY = "p93jhgh689SBReK6ghtw62"
    private const val STREAM_MD5_SALT = "XGRlBW9FXlekgbPrRHuSiA"
    private const val MAX_LYRICS_BYTES = 100_000

    private val persistence = DesktopPersistence()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(12))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private val _account = MutableStateFlow<YandexAccount?>(null)
    val account: StateFlow<YandexAccount?> = _account.asStateFlow()
    val isConnected: Boolean get() = _account.value != null
    private var rotorBatchId: String? = null
    private data class CachedStream(val value: DesktopStream, val expiresAtMillis: Long)
    private val streamCache = ConcurrentHashMap<String, CachedStream>()
    private val streamLocks = ConcurrentHashMap<String, Mutex>()
    private var rotorSessionId: String? = null
    private var rotorSessionBatchId: String? = null
    private val rotorSessionPlayedIds = ArrayList<String>()
    private val rotorSessionTrackBatches = HashMap<String, String>()

    suspend fun restore() {
        val token = readToken() ?: run {
            _account.value = null
            return
        }
        runCatching { accountFor(token) }
            .onSuccess { _account.value = it }
            .onFailure { failure ->
                DesktopTrackLog.log("Yandex account restore failed: ${failure.message}")
                // Keep the protected token on transient network failures. A 401/403 is
                // definitive and should send the listener back to the sign-in prompt.
                if ((failure as? YandexApiException)?.status in setOf(401, 403)) {
                    clearToken()
                    _account.value = null
                    clearStreamCache()
                }
            }
    }

    suspend fun connect(rawToken: String): Result<YandexAccount> = withContext(Dispatchers.IO) {
        runCatching {
            val token = rawToken.trim()
            require(token.length >= 20) { "Введённый токен слишком короткий." }
            val verified = accountFor(token)
            check(saveToken(token)) {
                "Системное защищённое хранилище недоступно. Токен не сохранён."
            }
            persistence.saveString(ACCOUNT_NAME_KEY, verified.name)
            _account.value = verified
            clearStreamCache()
            exploreShelvesCache.clear()
            DesktopTrackLog.log("Yandex Music connected as ${verified.name}")
            verified
        }
    }

    fun disconnect() {
        clearToken()
        _account.value = null
        rotorBatchId = null
        rotorSessionId = null
        rotorSessionBatchId = null
        rotorSessionPlayedIds.clear()
        rotorSessionTrackBatches.clear()
        exploreShelvesCache.clear()
        clearStreamCache()
        DesktopTrackLog.log("Yandex Music disconnected")
    }

    private fun clearStreamCache() {
        streamCache.clear()
        streamLocks.clear()
    }

    private fun saveToken(token: String): Boolean {
        val bytes = token.toByteArray(StandardCharsets.UTF_8)
        return when {
            DesktopPlatform.isWindows -> {
                val protected = DesktopWindowsCrypto.protect(bytes) ?: return false
                DesktopPreferenceChunks.write(persistence.preferences, TOKEN_KEY, Base64.getEncoder().encodeToString(protected))
                true
            }
            DesktopPlatform.isLinux -> DesktopSecretStore.store(
                "LUMEN Yandex Music",
                mapOf("application" to APP_ID, "purpose" to "oauth"),
                bytes,
            )
            else -> false
        }
    }

    private fun readToken(): String? {
        return when {
            DesktopPlatform.isWindows -> {
                val encoded = DesktopPreferenceChunks.read(persistence.preferences, TOKEN_KEY) ?: return null
                runCatching { Base64.getDecoder().decode(encoded) }
                    .getOrNull()
                    ?.let(DesktopWindowsCrypto::unprotect)
                    ?.toString(StandardCharsets.UTF_8)
                    ?.takeIf(String::isNotBlank)
            }
            DesktopPlatform.isLinux -> DesktopSecretStore.lookup(
                mapOf("application" to APP_ID, "purpose" to "oauth"),
            )?.toString(StandardCharsets.UTF_8)?.takeIf(String::isNotBlank)
            else -> null
        }
    }

    private fun clearToken() {
        if (DesktopPlatform.isWindows) DesktopPreferenceChunks.remove(persistence.preferences, TOKEN_KEY)
        if (DesktopPlatform.isLinux) {
            DesktopSecretStore.remove(mapOf("application" to APP_ID, "purpose" to "oauth"))
        }
        persistence.saveString(ACCOUNT_NAME_KEY, "")
    }

    private suspend fun activeToken(): String =
        readToken() ?: throw IllegalStateException("Сначала подключите аккаунт Яндекс Музыки в настройках LUMEN.")

    private suspend fun accountFor(token: String): YandexAccount {
        val root = request(token, "/account/status")
        val account = root.obj("result")?.obj("account")
            ?: throw IllegalStateException("Яндекс не вернул данные аккаунта.")
        val uid = account.string("uid") ?: throw IllegalStateException("В аккаунте Яндекса отсутствует UID.")
        val name = account.string("display_name")
            ?: account.string("login")
            ?: account.string("fullName")
            ?: "Яндекс Музыка"
        return YandexAccount(uid, name)
    }

    private class YandexApiException(val status: Int, message: String) : IllegalStateException(message)

    private suspend fun request(
        token: String,
        endpoint: String,
        method: String = "GET",
        body: String? = null,
    ): JsonObject = withContext(Dispatchers.IO) {
        val builder = HttpRequest.newBuilder(URI.create(API + endpoint))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "OAuth $token")
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody())
        } else {
            builder.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body))
        }
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() !in 200..299) {
            throw YandexApiException(response.statusCode(), apiError(response.body(), response.statusCode()))
        }
        val root = runCatching { json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
            ?: throw IllegalStateException("Яндекс вернул некорректный JSON.")
        val error = root.obj("error")
        if (error != null) {
            val message = error.string("message") ?: error.string("name") ?: "Ошибка API Яндекс Музыки."
            throw IllegalStateException(message)
        }
        root
    }

    private fun apiError(body: String, status: Int): String {
        val message = runCatching {
            json.parseToJsonElement(body).jsonObject.obj("error")?.string("message")
        }.getOrNull()
        return message ?: when (status) {
            401, 403 -> "Яндекс отклонил токен. Проверьте авторизацию."
            404 -> "Яндекс не нашёл запрошенную композицию."
            429 -> "Яндекс временно ограничил частоту запросов. Попробуйте позже."
            else -> "Яндекс Музыка вернула HTTP $status."
        }
    }

    suspend fun search(query: String, filter: SearchFilter = SearchFilter.ALL): Result<List<SearchResult>> =
        runCatching {
            val text = query.trim().take(100)
            if (text.length < 2) return@runCatching emptyList()
            val token = activeToken()
            val root = request(token, "/search?text=${enc(text)}&type=all&page=0")
            val result = root.obj("result") ?: return@runCatching emptyList()
            val tracks = result.obj("tracks")?.array("results").orEmpty()
                .mapNotNull { it.asTrack() }
            val artists = result.obj("artists")?.array("results").orEmpty()
                .mapNotNull { item ->
                    val id = item.string("id") ?: return@mapNotNull null
                    BrowseItem(
                        browseId = "ym:artist:$id",
                        title = item.string("name") ?: "Исполнитель",
                        subtitle = "Исполнитель",
                        thumbnailUrl = item.artistCover(),
                        type = BrowseType.ARTIST,
                    )
                }
            val albums = result.obj("albums")?.array("results").orEmpty()
                .mapNotNull { item ->
                    val id = item.string("id") ?: return@mapNotNull null
                    BrowseItem(
                        browseId = "ym:album:$id",
                        title = item.string("title") ?: "Альбом",
                        subtitle = item.artistNames(),
                        thumbnailUrl = item.coverUrl(),
                        type = BrowseType.ALBUM,
                    )
                }
            val playlists = result.obj("playlists")?.array("results").orEmpty()
                .mapNotNull { item ->
                    val kind = item.string("kind") ?: return@mapNotNull null
                    val uid = item.obj("owner")?.string("uid") ?: _account.value?.uid ?: return@mapNotNull null
                    BrowseItem(
                        browseId = "ym:playlist:$uid:$kind",
                        title = item.string("title") ?: "Плейлист",
                        subtitle = "Плейлист",
                        thumbnailUrl = item.coverUrl(),
                        type = BrowseType.PLAYLIST,
                    )
                }

            buildList {
                when (filter) {
                    SearchFilter.ALL -> {
                        tracks.firstOrNull()?.let { add(SearchResult.TopTrack(it)) }
                        tracks.drop(1).forEach { add(SearchResult.Track(it)) }
                        artists.forEach { add(SearchResult.Browse(it)) }
                        albums.forEach { add(SearchResult.Browse(it)) }
                        playlists.forEach { add(SearchResult.Browse(it)) }
                    }
                    SearchFilter.SONGS, SearchFilter.VIDEOS -> tracks.forEach { add(SearchResult.Track(it)) }
                    SearchFilter.ARTISTS -> artists.forEach { add(SearchResult.Browse(it)) }
                    SearchFilter.ALBUMS -> albums.forEach { add(SearchResult.Browse(it)) }
                    SearchFilter.PLAYLISTS -> playlists.forEach { add(SearchResult.Browse(it)) }
                }
            }
        }

    /**
     * Home is Yandex's own landing, not a radio queue. Ask for the complete set of landing
     * blocks once and render their embedded entities; do not make a follow-up request per card.
     */
    suspend fun home(): Result<HomeFeed> = runCatching {
        val token = activeToken()
        val uid = _account.value?.uid ?: accountFor(token).uid
        val blocks = "personalplaylists,promotions,new-releases,new-playlists,mixes,chart,artists,albums,playlists,play_contexts"
        val landing = request(token, "/landing3?blocks=$blocks&eitherUserId=${enc(uid)}")
            .obj("result") ?: error("Яндекс не вернул главную страницу.")
        val shelves = landing.array("blocks").orEmpty().mapNotNull(::landingShelf)
            .filter { it.items.isNotEmpty() }
        HomeFeed(shelves = shelves, continuation = null)
    }

    private fun landingShelf(block: JsonObject): HomeShelf? {
        val title = block.string("title")?.takeIf(String::isNotBlank) ?: return null
        val items = block.array("entities").orEmpty().flatMap { entity ->
            if (entity.string("type") == "play-context") {
                // A play-context entity is a ready-made set of tracks, not a radio station.
                entity.obj("data")?.array("tracks").orEmpty().mapNotNull { track ->
                    track.asTrack()?.let { song ->
                        ShelfItem(song.title, song.artist, song.thumbnailUrl, song.videoId, null)
                    }
                }
            } else {
                listOfNotNull(landingShelfItem(entity))
            }
        }.distinctBy { it.videoId ?: it.browseId ?: it.title }
        return if (items.isEmpty()) null else HomeShelf(title = title, items = items)
    }

    private fun landingShelfItem(entity: JsonObject): ShelfItem? {
        val type = entity.string("type") ?: return null
        val data = entity.obj("data") ?: return null
        return when (type) {
            "personal-playlist" -> {
                val playlist = data.obj("data") ?: return null
                val generatedType = data.string("type") ?: return null
                val personalId = when (generatedType) {
                    "playlistOfTheDay" -> "daily"
                    "missedLikes", "recentTracks", "neverHeard", "podcasts", "origin" -> generatedType
                    else -> return null
                }
                ShelfItem(
                    title = playlist.string("title") ?: "Персональная подборка",
                    subtitle = "${playlist.int("trackCount") ?: 0} треков",
                    thumbnailUrl = playlist.coverUrl(),
                    videoId = null,
                    browseId = "ym:generated:$personalId",
                )
            }
            "playlist" -> {
                val uid = data.string("uid") ?: return null
                val kind = data.string("kind") ?: return null
                ShelfItem(
                    title = data.string("title") ?: "Плейлист",
                    subtitle = "${data.int("trackCount") ?: 0} треков",
                    thumbnailUrl = data.coverUrl(),
                    videoId = null,
                    browseId = "ym:playlist:$uid:$kind",
                )
            }
            "album" -> {
                val id = data.string("id") ?: return null
                ShelfItem(
                    title = data.string("title") ?: "Альбом",
                    subtitle = data.artistNames(),
                    thumbnailUrl = data.coverUrl(),
                    videoId = null,
                    browseId = "ym:album:$id",
                )
            }
            "artist" -> {
                val id = data.string("id") ?: return null
                ShelfItem(
                    title = data.string("name") ?: "Исполнитель",
                    subtitle = "Исполнитель",
                    thumbnailUrl = data.artistCover(),
                    videoId = null,
                    browseId = "ym:artist:$id",
                )
            }
            "promotion" -> {
                val rawUrl = data.string("url").orEmpty()
                val browseId = yandexBrowseIdFromUrl(rawUrl)
                ShelfItem(
                    title = data.string("title") ?: data.string("heading") ?: "Рекомендация",
                    subtitle = data.string("subtitle").orEmpty(),
                    thumbnailUrl = data.string("image")?.let { coverUrl(it, 600) }
                        ?: data.coverUrl(),
                    videoId = null,
                    browseId = browseId,
                )
            }
            "chart-item" -> {
                val trackData = data.obj("track") ?: data
                val song = trackData.asTrack() ?: return null
                ShelfItem(song.title, song.artist, song.thumbnailUrl, song.videoId, null)
            }
            "mix-link" -> {
                val url = data.string("url") ?: return null
                val tag = url.trimEnd('/').substringAfterLast('/').takeIf(String::isNotBlank) ?: return null
                ShelfItem(
                    title = data.string("title") ?: "Подборка",
                    subtitle = data.string("subtitle") ?: data.string("description").orEmpty(),
                    thumbnailUrl = data.coverUrl() ?: data.artistCover(),
                    videoId = null,
                    browseId = "ym:tag:$tag",
                )
            }
            else -> null
        }
    }

    suspend fun waveStations(): Result<List<DesktopWaveStation>> = runCatching {
        val token = activeToken()
        val byDashboard = runCatching {
            val dashboard = request(token, "/rotor/stations/dashboard").obj("result")
                ?: error("Пустой дашборд радиостанций.")
            dashboard.array("stations").orEmpty().mapNotNull { result ->
                val station = result.obj("station") ?: return@mapNotNull null
                val id = station.obj("id") ?: return@mapNotNull null
                val type = id.string("type") ?: return@mapNotNull null
                val tag = id.string("tag") ?: return@mapNotNull null
                val stationId = "$type:$tag"
                DesktopWaveStation(
                    title = result.string("customName")
                        ?: result.string("rupTitle")
                        ?: station.string("name")
                        ?: stationId,
                    subtitle = result.string("rupDescription")
                        ?: station.string("description").orEmpty(),
                    stationId = stationId,
                    imageUrl = station.string("fullImageUrl")?.let { coverUrl(it, 600) }
                        ?: station.obj("icon")?.string("imageUrl")?.let { coverUrl(it, 600) },
                )
            }
        }.getOrDefault(emptyList())

        val byContexts = runCatching {
            val settings = request(token, "/rotor/wave/settings?seeds=user%3Aonyourwave").obj("result")
                ?: error("Яндекс не вернул настройки волны.")
            settings.array("blocks").orEmpty().flatMap { block ->
                block.array("items").orEmpty().mapNotNull { item ->
                    val id = item.obj("id") ?: return@mapNotNull null
                    val type = id.string("type") ?: return@mapNotNull null
                    val tag = id.string("tag") ?: return@mapNotNull null
                    DesktopWaveStation(
                        title = item.string("name") ?: "$type:$tag",
                        subtitle = item.string("description").orEmpty(),
                        stationId = "$type:$tag",
                        imageUrl = item.string("fullImageUrl")?.let { coverUrl(it, 600) }
                            ?: item.obj("icon")?.string("imageUrl")?.let { coverUrl(it, 600) },
                    )
                }
            }
        }.getOrDefault(emptyList())

        val stations = (byDashboard + byContexts)
            .filterNot { it.stationId == "user:onyourwave" }
            .distinctBy(DesktopWaveStation::stationId)
        listOf(DesktopWaveStation("Моя волна", "Персональный поток", "user:onyourwave")) + stations
    }

    suspend fun stationRadio(stationId: String, queueTrackId: String? = null): Result<List<Song>> = runCatching {
        require(stationId.matches(Regex("[a-zA-Z]+:[a-zA-Z0-9_-]+"))) { "Некорректная станция Яндекс Музыки." }
        val token = activeToken()
        val params = buildString {
            append("settings2=true")
            queueTrackId?.let { append("&queue=").append(enc(trackId(it))) }
        }
        val root = request(token, "/rotor/station/$stationId/tracks?$params")
        val result = root.obj("result") ?: error("Яндекс не вернул треки станции.")
        rotorBatchId = result.string("batchId")
        result.array("sequence").orEmpty().mapNotNull { item ->
            (item.obj("track") ?: item).asTrack()
        }
    }

    /**
     * Create a modern Rotor session. Yandex returns a session id and its first batch;
     * subsequent batches and feedback are tied to that id.
     */
    suspend fun startRadioSession(
        seed: String,
        diversity: String,
        language: String,
    ): Result<DesktopWaveBatch> = runCatching {
        require(seed.matches(Regex("[a-zA-Z]+:[a-zA-Z0-9_-]+"))) { "Некорректная станция Яндекс Музыки." }
        require(diversity in setOf("default", "favorite", "popular", "discover"))
        require(language in setOf("any", "russian", "not-russian"))
        val seeds = buildList {
            add(seed)
            if (diversity != "default") add("settingDiversity:$diversity")
            if (language != "any") add("settingLanguage:$language")
        }
        val seedJson = seeds.joinToString(prefix = "[", postfix = "]") { quoted(it) }
        val payload = "{\"seeds\":$seedJson,\"includeTracksInResponse\":true}"
        val root = request(activeToken(), "/rotor/session/new", "POST", payload)
        val result = root.obj("result") ?: error("Яндекс не вернул радиосессию.")
        rotorSessionId = result.string("radioSessionId")
            ?: error("Яндекс не вернул ID радиосессии.")
        rotorSessionBatchId = result.string("batchId")
        rotorSessionPlayedIds.clear()
        rotorSessionTrackBatches.clear()
        rotorBatchId = rotorSessionBatchId
        val tracks = result.array("sequence").orEmpty()
            .mapNotNull { item -> (item.obj("track") ?: item).asTrack() }
            .distinctBy(Song::videoId)
        rotorSessionBatchId?.let { batch ->
            tracks.forEach { rotorSessionTrackBatches[trackId(it.videoId)] = batch }
        }
        if (tracks.isEmpty()) error("Яндекс создал волну, но не вернул первую партию треков.")
        DesktopWaveBatch(tracks, rotorSessionBatchId)
    }

    /** Fetch the next session batch using the IDs already played in this session. */
    suspend fun nextRadioSessionBatch(): Result<DesktopWaveBatch> = runCatching {
        val sessionId = rotorSessionId ?: error("Радиосессия ещё не запущена.")
        val queueJson = rotorSessionPlayedIds.distinct().joinToString(prefix = "[", postfix = "]") { id ->
            quoted(id)
        }
        val root = request(
            activeToken(),
            "/rotor/session/${enc(sessionId)}/tracks",
            "POST",
            "{\"queue\":$queueJson}",
        )
        val result = root.obj("result") ?: error("Яндекс не вернул продолжение волны.")
        if (result.boolean("unknownSession") == true) {
            rotorSessionId = null
            error("Сессия волны завершилась. Запусти её снова.")
        }
        rotorSessionBatchId = result.string("batchId")
        rotorBatchId = rotorSessionBatchId
        val tracks = result.array("sequence").orEmpty()
            .mapNotNull { item -> (item.obj("track") ?: item).asTrack() }
            .distinctBy(Song::videoId)
        rotorSessionBatchId?.let { batch ->
            tracks.forEach { rotorSessionTrackBatches[trackId(it.videoId)] = batch }
        }
        DesktopWaveBatch(tracks, rotorSessionBatchId)
    }

    /**
     * Send listening feedback to the active session. Finished/skipped tracks are
     * also remembered for the next batch so Yandex does not repeat them.
     */
    suspend fun sendRadioSessionFeedback(
        event: String,
        song: Song? = null,
        totalPlayedSeconds: Int? = null,
    ) {
        val allowed = setOf("radioStarted", "trackStarted", "trackFinished", "skip")
        if (event !in allowed) return
        val sessionId = rotorSessionId ?: return
        val songId = song?.let { trackId(it.videoId) }
        if (event == "trackFinished" || event == "skip") {
            songId?.let { if (it !in rotorSessionPlayedIds) rotorSessionPlayedIds += it }
        }
        runCatching {
            val token = activeToken()
            val timestamp = quoted(java.time.Instant.now().toString())
            val fields = mutableListOf(
                "\"type\":${quoted(event)}",
                "\"timestamp\":$timestamp",
            )
            songId?.let { fields += "\"trackId\":${quoted(it)}" }
            totalPlayedSeconds?.let { fields += "\"totalPlayedSeconds\":${it.coerceAtLeast(0)}" }
            val batchId = songId?.let { rotorSessionTrackBatches[it] } ?: rotorSessionBatchId
            val batch = batchId?.let { ",\"batchId\":${quoted(it)}" }.orEmpty()
            val payload = "{\"event\":{${fields.joinToString(",")}}$batch}"
            request(token, "/rotor/session/${enc(sessionId)}/feedback", "POST", payload)
        }.onFailure { DesktopTrackLog.log("Yandex radio session feedback failed: ${it.message}") }
    }

    suspend fun moreHome(@Suppress("UNUSED_PARAMETER") token: String): Result<HomeFeed> =
        Result.success(HomeFeed(emptyList(), null))

    suspend fun homeRecentlyPlayed(): Result<HomeShelf?> = runCatching {
        val songs = history().getOrDefault(emptyList()).take(12)
        if (songs.isEmpty()) null else HomeShelf(
            title = "Недавно прослушано",
            items = songs.map { ShelfItem(it.title, it.artist, it.thumbnailUrl, it.videoId, null) },
        )
    }

    suspend fun homeSupplement(@Suppress("UNUSED_PARAMETER") browseId: String): Result<List<HomeShelf>> =
        Result.success(emptyList())

    val HOME_SUPPLEMENT_BROWSE_IDS: List<String> get() = emptyList()

    private val exploreShelvesCache = java.util.concurrent.ConcurrentHashMap<String, List<HomeShelf>>()

    /**
     * Desktop Explore used to return an empty list here, which made the page look
     * as if Yandex had no discovery feed. Keep the categories local and resolve
     * their contents lazily from the signed-in Yandex account when opened.
     */
    suspend fun moodAndGenres(): Result<List<MoodGenreSection>> = runCatching {
        activeToken()
        listOf(
            MoodGenreSection(
                title = "Для тебя",
                items = listOf(
                    MoodGenre("Плейлист дня", "ym:explore:daily", null),
                    MoodGenre("Тайник", "ym:explore:stash", null),
                    MoodGenre("Премьера", "ym:explore:premiere", null),
                    MoodGenre("Дежавю", "ym:explore:dejavu", null),
                    MoodGenre("Подкасты недели", "ym:explore:podcasts", null),
                ),
            ),
            MoodGenreSection(
                title = "Открывай музыку",
                items = listOf(
                    MoodGenre("Тренды и новинки", "ym:explore:trends", null),
                    MoodGenre("Новые плейлисты", "ym:explore:playlists", null),
                    MoodGenre("Рекомендации", "ym:explore:recommendations", null),
                    MoodGenre("Хиты России", "ym:explore:hits", null),
                    MoodGenre("Мировой чарт", "ym:explore:world", null),
                    MoodGenre("Радио по трекам", "ym:explore:radio", null),
                ),
            ),
        )
    }

    suspend fun moodGenreShelves(
        browseId: String,
        @Suppress("UNUSED_PARAMETER") params: String?,
    ): Result<List<HomeShelf>> = runCatching {
        exploreShelvesCache[browseId] ?: loadExploreShelves(activeToken(), browseId)
            .also { exploreShelvesCache[browseId] = it }
    }

    suspend fun moodGenreArtwork(
        browseId: String,
        @Suppress("UNUSED_PARAMETER") params: String?,
    ): Result<String?> = runCatching {
        val token = activeToken()
        when (browseId) {
            "ym:explore:daily" -> personalPlaylistShelf(token, "daily", "Плейлист дня").items.firstOrNull()?.thumbnailUrl
            "ym:explore:stash" -> personalPlaylistShelf(token, "missedLikes", "Тайник").items.firstOrNull()?.thumbnailUrl
            "ym:explore:premiere" -> personalPlaylistShelf(token, "recentTracks", "Премьера").items.firstOrNull()?.thumbnailUrl
            "ym:explore:dejavu" -> personalPlaylistShelf(token, "neverHeard", "Дежавю").items.firstOrNull()?.thumbnailUrl
            "ym:explore:podcasts" -> personalPlaylistShelf(token, "podcasts", "Подкасты недели").items.firstOrNull()?.thumbnailUrl
            "ym:explore:hits", "ym:explore:radio", "ym:explore:world" -> {
                val world = browseId == "ym:explore:world"
                val chart = request(token, "/landing3/chart/${if (world) "world" else "russia"}")
                    .obj("result") ?: return@runCatching null
                val rows = (chart.obj("chart") ?: chart).array("tracks").orEmpty()
                rows.firstNotNullOfOrNull { (it.obj("track") ?: it).asTrack()?.thumbnailUrl }
            }
            "ym:explore:trends" -> {
                val landing = request(token, "/landing3/new-releases").obj("result")
                    ?: return@runCatching null
                val id = (landing["newReleases"] as? JsonArray).orEmpty()
                    .firstNotNullOfOrNull { it.jsonPrimitive.contentOrNull?.takeIf { value -> value.matches(Regex("\\d+")) } }
                    ?: return@runCatching null
                request(token, "/albums/$id/with-tracks").obj("result")?.coverUrl()
            }
            "ym:explore:playlists" -> {
                val landing = request(token, "/landing3/new-playlists").obj("result")
                    ?: return@runCatching null
                val first = landing.array("newPlaylists").orEmpty().firstOrNull()
                    ?: return@runCatching null
                val uid = first.string("uid") ?: return@runCatching null
                val kind = first.string("kind") ?: return@runCatching null
                request(token, "/users/$uid/playlists/$kind").obj("result")?.coverUrl()
            }
            "ym:explore:recommendations" -> {
                val uid = _account.value?.uid ?: accountFor(token).uid
                val landing = request(
                    token,
                    "/landing3?blocks=personalplaylists,playlists,albums,new-playlists,new-releases&eitherUserId=${enc(uid)}",
                ).obj("result") ?: return@runCatching null
                landing.array("blocks").orEmpty()
                    .asSequence()
                    .flatMap { (it["entities"] as? JsonArray).orEmpty().asSequence() }
                    .mapNotNull { entity ->
                        val data = entity.obj("data") ?: return@mapNotNull null
                        when (entity.string("type")) {
                            "personal-playlist" -> data.obj("data")?.coverUrl()
                            "playlist", "album" -> data.coverUrl()
                            else -> null
                        }
                    }
                    .firstOrNull()
            }
            else -> null
        }
    }

    private suspend fun loadExploreShelves(token: String, browseId: String): List<HomeShelf> {
        val shelves = when (browseId) {
            "ym:explore:hits", "ym:explore:radio", "ym:explore:world" -> {
                val world = browseId == "ym:explore:world"
                val chart = request(token, "/landing3/chart/${if (world) "world" else "russia"}")
                    .obj("result") ?: error("Яндекс не вернул чарт.")
                val rows = (chart.obj("chart") ?: chart).array("tracks").orEmpty()
                val songs = rows.mapNotNull { (it.obj("track") ?: it).asTrack() }
                require(songs.isNotEmpty()) { "Яндекс пока не вернул треки чарта." }
                listOf(
                    HomeShelf(
                        title = when (browseId) {
                            "ym:explore:radio" -> "Радио по трекам"
                            "ym:explore:world" -> "Мировой чарт"
                            else -> "Хиты России"
                        },
                        subtitle = when (browseId) {
                            "ym:explore:radio" -> "Выбери трек и запусти персональную волну"
                            "ym:explore:world" -> "Популярные треки со всего мира"
                            else -> "Популярные треки в России"
                        },
                        items = songs.map { ShelfItem(it.title, it.artist, it.thumbnailUrl, it.videoId, null) },
                    ),
                )
            }
            "ym:explore:daily" -> listOf(personalPlaylistShelf(token, "daily", "Плейлист дня"))
            "ym:explore:stash" -> listOf(personalPlaylistShelf(token, "missedLikes", "Тайник"))
            "ym:explore:premiere" -> listOf(personalPlaylistShelf(token, "recentTracks", "Премьера"))
            "ym:explore:dejavu" -> listOf(personalPlaylistShelf(token, "neverHeard", "Дежавю"))
            "ym:explore:podcasts" -> listOf(personalPlaylistShelf(token, "podcasts", "Подкасты недели"))
            "ym:explore:recommendations" -> loadRecommendationShelves(token)
            "ym:explore:trends" -> loadNewReleaseShelves(token)
            "ym:explore:playlists" -> loadNewPlaylistShelves(token)
            else -> error("Неизвестный раздел Explore Яндекс Музыки.")
        }.filter { it.items.isNotEmpty() }
        require(shelves.isNotEmpty()) { "Яндекс пока не вернул содержимое этого раздела." }
        return shelves
    }

    private suspend fun personalPlaylistShelf(
        token: String,
        kind: String,
        fallbackTitle: String,
    ): HomeShelf {
        val generated = request(token, "/playlists/personal/${enc(kind)}").obj("result")
            ?: error("Яндекс не вернул плейлист «$fallbackTitle».")
        if (generated.boolean("ready") == false) {
            error("Яндекс ещё формирует плейлист «$fallbackTitle». Попробуйте позже.")
        }
        val playlist = generated.obj("data")
            ?: error("Плейлист «$fallbackTitle» пока недоступен для этого аккаунта.")
        val title = playlist.string("title")?.takeIf(String::isNotBlank) ?: fallbackTitle
        val count = playlist.int("trackCount") ?: playlist.array("tracks").orEmpty().size
        return HomeShelf(
            title = fallbackTitle,
            subtitle = generated.string("previewDescription") ?: "Персональная подборка Яндекс Музыки",
            items = listOf(
                ShelfItem(
                    title = title,
                    subtitle = "$count треков",
                    thumbnailUrl = playlist.coverUrl(),
                    videoId = null,
                    browseId = "ym:generated:$kind",
                ),
            ),
        )
    }

    private suspend fun loadRecommendationShelves(token: String): List<HomeShelf> {
        val uid = _account.value?.uid ?: accountFor(token).uid
        val landing = request(
            token,
            "/landing3?blocks=personalplaylists,playlists,albums,new-playlists,new-releases&eitherUserId=${enc(uid)}",
        ).obj("result") ?: error("Яндекс не вернул рекомендации.")
        val blocks = landing.array("blocks").orEmpty()
        return blocks.mapNotNull { block ->
            val title = block.string("title")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val entities = (block["entities"] as? JsonArray).orEmpty()
            val items = entities.mapNotNull { entity ->
                val data = entity.obj("data") ?: return@mapNotNull null
                when (entity.string("type")) {
                    "personal-playlist" -> {
                        val playlist = data.obj("data") ?: return@mapNotNull null
                        val generatedType = data.string("type") ?: return@mapNotNull null
                        val personalId = if (generatedType == "playlistOfTheDay") "daily" else generatedType
                        if (personalId !in setOf("daily", "missedLikes", "recentTracks", "neverHeard", "podcasts", "origin")) {
                            return@mapNotNull null
                        }
                        ShelfItem(
                            title = playlist.string("title") ?: "Персональная подборка",
                            subtitle = "${playlist.int("trackCount") ?: 0} треков",
                            thumbnailUrl = playlist.coverUrl(),
                            videoId = null,
                            browseId = "ym:generated:$personalId",
                        )
                    }
                    "playlist" -> {
                        val uidValue = data.string("uid") ?: return@mapNotNull null
                        val kind = data.string("kind") ?: return@mapNotNull null
                        ShelfItem(
                            title = data.string("title") ?: "Плейлист",
                            subtitle = "${data.int("trackCount") ?: 0} треков",
                            thumbnailUrl = data.coverUrl(),
                            videoId = null,
                            browseId = "ym:playlist:$uidValue:$kind",
                        )
                    }
                    "album" -> {
                        val id = data.string("id") ?: return@mapNotNull null
                        ShelfItem(
                            title = data.string("title") ?: "Альбом",
                            subtitle = data.artistNames(),
                            thumbnailUrl = data.coverUrl(),
                            videoId = null,
                            browseId = "ym:album:$id",
                        )
                    }
                    else -> null
                }
            }
            if (items.isEmpty()) null else HomeShelf(title, items)
        }
    }

    private suspend fun loadNewReleaseShelves(token: String): List<HomeShelf> {
        val landing = request(token, "/landing3/new-releases").obj("result")
            ?: error("Яндекс не вернул новые релизы.")
        val ids = (landing["newReleases"] as? JsonArray).orEmpty()
            .mapNotNull { it.jsonPrimitive.contentOrNull }
            .filter { it.matches(Regex("\\d+")) }
            .distinct()
            .take(12)
        val items = ids.mapNotNull { id ->
            val album = runCatching { request(token, "/albums/$id/with-tracks").obj("result") }.getOrNull()
                ?: return@mapNotNull null
            ShelfItem(
                title = album.string("title") ?: "Новый релиз",
                subtitle = album.artistNames(),
                thumbnailUrl = album.coverUrl(),
                videoId = null,
                browseId = "ym:album:$id",
            )
        }
        return listOf(HomeShelf("Новые релизы", items))
    }

    private suspend fun loadNewPlaylistShelves(token: String): List<HomeShelf> {
        val landing = request(token, "/landing3/new-playlists").obj("result")
            ?: error("Яндекс не вернул новые плейлисты.")
        val rows = landing.array("newPlaylists").orEmpty().take(12)
        val items = rows.mapNotNull { row ->
            val uid = row.string("uid") ?: return@mapNotNull null
            val kind = row.string("kind") ?: return@mapNotNull null
            val playlist = runCatching { request(token, "/users/$uid/playlists/$kind").obj("result") }.getOrNull()
                ?: return@mapNotNull null
            ShelfItem(
                title = playlist.string("title") ?: "Плейлист",
                subtitle = "${playlist.int("trackCount") ?: 0} треков",
                thumbnailUrl = playlist.coverUrl(),
                videoId = null,
                browseId = "ym:playlist:$uid:$kind",
            )
        }
        return listOf(HomeShelf("Новые плейлисты", items))
    }

    suspend fun myWave(seedTrackId: String? = null): Result<List<Song>> = runCatching {
        val token = activeToken()
        val params = buildString {
            append("settings2=true")
            seedTrackId?.let { append("&queue=").append(enc(trackId(it))) }
        }
        val root = request(token, "/rotor/station/user:onyourwave/tracks?$params")
        val result = root.obj("result") ?: throw IllegalStateException("Пустой ответ Моей волны.")
        rotorBatchId = result.string("batchId")
        result.array("sequence").orEmpty().mapNotNull { item ->
            (item.obj("track") ?: item).asTrack()
        }
    }

    suspend fun radio(seedTrackId: String): Result<List<Song>> = myWave(seedTrackId)

    /**
     * Save real Yandex rotor preferences for the user's My Wave station.
     * The backend currently accepts these values through the JSON settings3 endpoint.
     */
    suspend fun setMyWaveSettings(
        stationId: String,
        moodEnergy: String,
        diversity: String,
        language: String,
    ): Result<Unit> = runCatching {
        require(stationId.matches(Regex("[a-zA-Z]+:[a-zA-Z0-9_-]+"))) { "Некорректная станция Яндекс Музыки." }
        require(moodEnergy in setOf("all", "fun", "active", "calm", "sad"))
        require(diversity in setOf("default", "favorite", "popular", "discover"))
        require(language in setOf("any", "russian", "not-russian"))
        val token = activeToken()
        val payload = "{\"moodEnergy\":${quoted(moodEnergy)}," +
            "\"diversity\":${quoted(diversity)}," +
            "\"language\":${quoted(language)}," +
            "\"type\":\"rotor\"}"
        request(token, "/rotor/station/$stationId/settings3", "POST", payload)
    }.map { Unit }

    suspend fun sendRadioFeedback(event: String, song: Song? = null, totalPlayedSeconds: Int? = null) {
        val allowed = setOf("radioStarted", "trackStarted", "trackFinished", "skip")
        if (event !in allowed) return
        runCatching {
            val token = activeToken()
            val batch = rotorBatchId?.let { "?batch-id=${enc(it)}" }.orEmpty()
            val payload = buildString {
                append("{\"event\":").append(quoted(event))
                append(",\"timestamp\":").append(quoted(java.time.Instant.now().toString()))
                song?.let { append(",\"trackId\":").append(quoted(trackId(it.videoId))) }
                totalPlayedSeconds?.let { append(",\"totalPlayedSeconds\":").append(it.coerceAtLeast(0)) }
                append("}")
            }
            request(token, "/rotor/station/user:onyourwave/feedback$batch", "POST", payload)
        }.onFailure { DesktopTrackLog.log("Yandex radio feedback failed: ${it.message}") }
    }

    suspend fun history(): Result<List<Song>> = runCatching {
        val token = activeToken()
        val uid = _account.value?.uid ?: accountFor(token).uid
        val root = request(token, "/users/$uid/history")
        root.obj("result")?.array("tracks").orEmpty().mapNotNull { item ->
            (item.obj("track") ?: item).asTrack()
        }
    }

    private suspend fun likedSongs(token: String, uid: String): List<Song> {
        val likesRoot = request(token, "/users/$uid/likes/tracks")
        val result = likesRoot.obj("result") ?: return emptyList()
        val entries = result.obj("library")?.array("tracks")
            ?: result.array("tracks")
            ?: emptyList()
        val ids = entries.mapNotNull { item ->
            val id = when (item) {
                is JsonObject -> {
                    val nested = item.obj("id")
                    val rawId = nested?.string("id") ?: item.string("id")
                    val albumId = nested?.string("albumId") ?: item.string("albumId")
                    if (!rawId.isNullOrBlank() && !albumId.isNullOrBlank()) "$rawId:$albumId" else rawId
                }
                else -> item.jsonPrimitive.contentOrNull
            }
            id?.takeIf { it.substringBefore(':').matches(Regex("\\d+")) }
        }.distinct()
        // Yandex accepts id:albumId for tracks from the Liked Music library. Keep the
        // album part here; the stream resolver later reduces it to the audio track ID.
        return coroutineScope {
            ids.chunked(50).chunked(4).flatMap { batchGroup ->
                batchGroup.map { batch ->
                    async {
                        val query = batch.joinToString(",")
                        request(token, "/tracks?track-ids=${enc(query)}")
                            .array("result").orEmpty()
                            .mapNotNull { it.asTrack() }
                    }
                }.awaitAll().flatten()
            }.distinctBy(Song::videoId)
        }
    }

    suspend fun library(): Result<LibraryPage> = runCatching {
        val token = activeToken()
        val account = _account.value ?: accountFor(token)
        _account.value = account
        // The likes and playlist catalogue are independent API calls: run them in
        // parallel, then resolve liked tracks in parallel batches inside likedSongs().
        val (liked, playlistsRoot) = coroutineScope {
            val likes = async { likedSongs(token, account.uid) }
            val playlists = async { request(token, "/users/${account.uid}/playlists/list") }
            likes.await() to playlists.await()
        }
        val playlists = playlistsRoot.array("result").orEmpty().mapNotNull { item ->
            val kind = item.string("kind") ?: return@mapNotNull null
            ShelfItem(
                title = item.string("title") ?: "Плейлист",
                subtitle = "${item.int("trackCount") ?: 0} треков",
                thumbnailUrl = item.coverUrl(),
                videoId = null,
                browseId = "ym:playlist:${account.uid}:$kind",
            )
        }
        val likedCollection = ShelfItem(
            title = "Мне нравится",
            subtitle = "${liked.size} треков",
            thumbnailUrl = liked.firstOrNull()?.thumbnailUrl,
            videoId = null,
            browseId = "ym:likes:${account.uid}",
        )
        LibraryPage(
            likedSongs = liked,
            librarySongs = emptyList(),
            shelves = listOfNotNull(
                HomeShelf("Коллекция", listOf(likedCollection)),
                if (playlists.isNotEmpty()) HomeShelf("Плейлисты", playlists) else null,
            ),
        )
    }

    suspend fun browse(browseId: String, fallback: BrowseItem? = null): Result<DesktopCollection> = runCatching {
        val token = activeToken()
        val parts = browseId.split(":")
        require(parts.size >= 3 && parts[0] == "ym") { "Неизвестный адрес страницы Яндекс Музыки." }
        val kind = parts[1]
        val id = parts.last()
        val result: JsonObject
        val rawTracks: List<JsonElement>
        var resolvedTracks: List<Song> = emptyList()
        val type: BrowseType
        when (kind) {
            "album" -> {
                result = request(token, "/albums/$id/with-tracks").obj("result") ?: JsonObject(emptyMap())
                rawTracks = result.array("volumes").orEmpty().flatMap { it.jsonArray }
                    .mapNotNull { it.obj("track") ?: it }
                type = BrowseType.ALBUM
            }
            "artist" -> {
                result = request(token, "/artists/$id/tracks?page=0&pageSize=50").obj("result")
                    ?: JsonObject(emptyMap())
                rawTracks = result.array("tracks").orEmpty()
                type = BrowseType.ARTIST
            }
            "playlist" -> {
                require(parts.size == 4) { "Неверная ссылка на плейлист." }
                val uid = parts[2]
                result = request(token, "/users/$uid/playlists/$id").obj("result") ?: JsonObject(emptyMap())
                rawTracks = result.array("tracks").orEmpty().mapNotNull { it.obj("track") ?: it }
                type = BrowseType.PLAYLIST
            }
            "generated" -> {
                val generated = request(token, "/playlists/personal/${enc(id)}").obj("result")
                    ?: error("Яндекс не вернул персональный плейлист.")
                if (generated.boolean("ready") == false) {
                    error("Яндекс ещё формирует эту персональную подборку. Попробуйте позже.")
                }
                result = generated.obj("data")
                    ?: error("Эта персональная подборка пока недоступна для аккаунта.")
                rawTracks = result.array("tracks").orEmpty().mapNotNull { it.obj("track") ?: it }
                type = BrowseType.PLAYLIST
            }
            "likes" -> {
                val uid = parts.getOrNull(2) ?: error("В карточке «Мне нравится» отсутствует ID аккаунта.")
                result = JsonObject(mapOf("title" to JsonPrimitive("Мне нравится")))
                resolvedTracks = likedSongs(token, uid)
                rawTracks = emptyList()
                type = BrowseType.PLAYLIST
            }
            "tag" -> {
                val tagResult = request(token, "/tags/$id/playlist-ids").obj("result")
                    ?: error("Яндекс не вернул эту подборку.")
                val tag = tagResult.obj("tag") ?: JsonObject(emptyMap())
                result = JsonObject(
                    mapOf(
                        "title" to JsonPrimitive(tag.string("name") ?: fallback?.title ?: "Подборка"),
                        "ogImage" to JsonPrimitive(tag.string("ogImage").orEmpty()),
                    ),
                )
                val ids = tagResult.array("ids").orEmpty().take(6)
                resolvedTracks = coroutineScope {
                    ids.map { playlistId ->
                        async {
                            val uid = playlistId.string("uid") ?: return@async emptyList()
                            val kind = playlistId.string("kind") ?: return@async emptyList()
                            runCatching {
                                request(token, "/users/$uid/playlists/$kind").obj("result")
                                    ?.array("tracks").orEmpty().mapNotNull { row ->
                                        (row.obj("track") ?: row).asTrack()
                                    }
                            }.getOrDefault(emptyList())
                        }
                    }.awaitAll().flatten().distinctBy(Song::videoId)
                }
                rawTracks = emptyList()
                type = BrowseType.PLAYLIST
            }
            else -> error("Этот тип страницы пока не поддерживается.")
        }
        val tracks = if (resolvedTracks.isNotEmpty()) resolvedTracks else rawTracks.mapNotNull { it.asTrack() }
        val title = when (kind) {
            "artist" -> result.obj("artist")?.string("name") ?: result.string("name")
            "likes" -> "Мне нравится"
            else -> result.string("title")
        } ?: fallback?.title ?: "Коллекция"
        val subtitle = when (type) {
            BrowseType.ALBUM -> result.array("artists").orEmpty().joinToString(", ") { it.string("name").orEmpty() }
            BrowseType.PLAYLIST -> "${tracks.size} треков"
            BrowseType.ARTIST -> "Исполнитель"
            else -> ""
        }
        DesktopCollection(
            browseId = browseId,
            title = title,
            subtitle = subtitle.ifBlank { fallback?.subtitle.orEmpty() },
            thumbnailUrl = result.coverUrl() ?: fallback?.thumbnailUrl,
            type = type,
            songs = tracks,
            continuation = null,
            owned = null,
        )
    }

    suspend fun track(trackVideoId: String): Result<Song> = runCatching {
        val id = trackId(trackVideoId)
        val root = request(activeToken(), "/tracks/$id")
        val track = root.array("result").orEmpty().firstOrNull()?.asTrack()
            ?: throw IllegalStateException("Яндекс не вернул эту композицию.")
        track
    }

    suspend fun prefetchStream(song: Song, maxKbps: Int = Int.MAX_VALUE) {
        stream(song, maxKbps).onFailure {
            DesktopTrackLog.log("Yandex stream prefetch failed for '${song.title}': ${it.message}")
        }
    }

    suspend fun stream(song: Song, maxKbps: Int = Int.MAX_VALUE): Result<DesktopStream> = runCatching {
        val id = trackId(song.videoId)
        val cacheKey = "$id:$maxKbps"
        val now = System.currentTimeMillis()
        streamCache[cacheKey]?.takeIf { it.expiresAtMillis > now }?.let { return@runCatching it.value }
        val lock = streamLocks.computeIfAbsent(cacheKey) { Mutex() }
        lock.withLock {
            val cached = streamCache[cacheKey]
            if (cached != null && cached.expiresAtMillis > System.currentTimeMillis()) {
                return@withLock cached.value
            }
            resolveStream(song, id, maxKbps).also { resolved ->
                streamCache[cacheKey] = CachedStream(
                    value = resolved,
                    expiresAtMillis = System.currentTimeMillis() + STREAM_CACHE_TTL_MS,
                )
                if (streamCache.size > MAX_STREAM_CACHE_ENTRIES) {
                    val currentTime = System.currentTimeMillis()
                    streamCache.entries.removeIf { it.value.expiresAtMillis <= currentTime }
                }
            }
        }
    }

    private suspend fun resolveStream(song: Song, id: String, maxKbps: Int): DesktopStream {
        val token = activeToken()
        val root = request(token, "/tracks/$id/download-info?can_use_streaming=true")
        val variants = root.array("result").orEmpty()
        val available = variants.filter { it.string("downloadInfoUrl")?.isNotBlank() == true }
        val withinCeiling = if (maxKbps == Int.MAX_VALUE) available else available.filter {
            (it.int("bitrateInKbps") ?: Int.MAX_VALUE) <= maxKbps
        }
        val variant = withinCeiling.sortedWith(
            compareByDescending<JsonElement> { it.string("codec") == "mp3" }
                .thenByDescending { it.int("bitrateInKbps") ?: 0 },
        ).firstOrNull() ?: throw IllegalStateException(
                "Яндекс не предоставил поток в выбранном качестве. Проверьте доступность трека, подписку или уменьшите ограничение качества.",
            )
        val manifestUrl = variant.string("downloadInfoUrl") ?: error("Пустой адрес аудиопотока.")
        val manifestUri = URI.create(manifestUrl)
        require(manifestUri.scheme == "https" && trustedYandexHost(manifestUri.host.orEmpty())) {
            "Яндекс вернул небезопасный адрес аудиопотока."
        }
        val xml = withContext(Dispatchers.IO) {
            val request = HttpRequest.newBuilder(manifestUri).timeout(Duration.ofSeconds(15))
                .header("User-Agent", USER_AGENT).GET().build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (response.statusCode() !in 200..299) throw YandexApiException(response.statusCode(), "Не удалось получить аудиоманифест.")
            response.body()
        }
        fun tag(name: String) = Regex("<$name>([^<]+)</$name>")
            .find(xml)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val host = tag("host")
        val path = tag("path")
        val timestamp = tag("ts")
        val salt = tag("s")
        require(host.isNotBlank() && path.startsWith("/") && timestamp.isNotBlank() && salt.isNotBlank()) {
            "Неполный аудиоманифест Яндекса."
        }
        require(trustedYandexHost(host)) { "Яндекс вернул недоверенный сервер аудио." }
        val signatureInput = STREAM_MD5_SALT + path.removePrefix("/") + salt
        val signature = MessageDigest.getInstance("MD5")
            .digest(signatureInput.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val url = "https://$host/get-mp3/$signature/$timestamp$path"
        DesktopTrackLog.log("Yandex Music resolved '${song.title}' (${variant.string("codec") ?: "audio"})")
        return DesktopStream(
            url = url,
            format = DesktopStreamFormat(
                codec = variant.string("codec") ?: "mp3",
                kbps = variant.int("bitrateInKbps"),
            ),
            sourceId = "yandex",
            durationSec = song.durationText?.let(::durationSeconds),
        )
    }

    suspend fun lyrics(song: Song): Result<YandexLyrics> = runCatching {
        val id = trackId(song.videoId)
        val token = activeToken()
        var lastFailure: Throwable? = null
        for (format in listOf("LRC", "TEXT")) {
            try {
                val timestamp = java.time.Instant.now().epochSecond
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(LYRICS_HMAC_KEY.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
                val signature = Base64.getEncoder().encodeToString(
                    mac.doFinal("$id$timestamp".toByteArray(StandardCharsets.UTF_8)),
                )
                val root = request(
                    token,
                    "/tracks/$id/lyrics?format=$format&timeStamp=$timestamp&sign=${enc(signature)}",
                )
                val result = root.obj("result") ?: JsonObject(emptyMap())
                var lyrics = result.string("lyrics").orEmpty()
                val download = result.string("downloadUrl")
                    ?: result.obj("downloadUrl")?.string("url")
                if (lyrics.isBlank() && !download.isNullOrBlank()) {
                    val uri = URI.create(download)
                    require(uri.scheme == "https" && trustedYandexHost(uri.host.orEmpty())) {
                        "Яндекс вернул недоверенный адрес текста песни."
                    }
                    lyrics = withContext(Dispatchers.IO) {
                        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12)).GET().build()
                        val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                        if (response.statusCode() !in 200..299) throw YandexApiException(response.statusCode(), "Не удалось скачать текст песни.")
                        require(response.body().toByteArray().size <= MAX_LYRICS_BYTES) { "Файл текста слишком большой." }
                        response.body()
                    }
                }
                lyrics = lyrics.trim().take(MAX_LYRICS_BYTES)
                if (lyrics.isNotBlank()) return@runCatching YandexLyrics(format, parseLyrics(lyrics, format, song.durationText))
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                if ((failure as? YandexApiException)?.status in setOf(401, 403)) throw failure
                lastFailure = failure
            }
        }
        throw lastFailure ?: IllegalStateException("Для этой композиции нет текста в Яндекс Музыке.")
    }

    private fun parseLyrics(raw: String, format: String, duration: String?): List<LyricLine> {
        val lines = raw.lines().map(String::trim).filter(String::isNotBlank)
        if (format == "TEXT") {
            // Plain TEXT has no timestamps. Do not invent timing; the player displays it as
            // an unsynchronised transcript rather than pretending its lines are time-aligned.
            return lines.map { text -> LyricLine(0L, text) }
        }
        val regex = Regex("^\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?](.*)$")
        return lines.flatMap { line ->
            regex.findAll(line).mapNotNull { match ->
                val minute = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                val second = match.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                val fraction = match.groupValues[3].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                val text = match.groupValues[4].trim()
                LyricLine((minute * 60 + second) * 1_000 + fraction, text)
            }.toList()
        }.sortedBy(LyricLine::timeMs)
    }

    suspend fun rate(songId: String, liked: Boolean): Result<Unit> = runCatching {
        val token = activeToken()
        val account = accountFor(token)
        val action = if (liked) "add" else "remove"
        request(token, "/users/${account.uid}/likes/tracks/$action?trackId=${enc(trackId(songId))}", "POST", "{}")
    }.map { Unit }

    private suspend fun createPlaylistCore(title: String, privacy: PlaylistPrivacy): Result<String> = runCatching {
        val token = activeToken()
        val uid = accountFor(token).uid
        val visibility = if (privacy == PlaylistPrivacy.PUBLIC) "public" else "private"
        val root = request(
            token,
            "/users/$uid/playlists/create?title=${enc(title)}&visibility=$visibility",
            "POST",
            "{}",
        )
        val kind = root.obj("result")?.string("kind")
            ?: error("Яндекс не вернул ID созданного плейлиста.")
        "$uid:$kind"
    }


    fun userPlaylists(items: List<com.music.rambox.data.model.ShelfItem>): List<com.music.rambox.data.model.UserPlaylist> =
        items.mapNotNull { item ->
            val id = item.browseId?.takeIf { it.startsWith("ym:playlist:") } ?: return@mapNotNull null
            com.music.rambox.data.model.UserPlaylist(
                playlistId = id.substringAfterLast(':'),
                title = item.title,
                subtitle = item.subtitle,
                thumbnailUrl = item.thumbnailUrl,
            )
        }

    suspend fun moreCollectionSongs(
        @Suppress("UNUSED_PARAMETER") token: String,
        @Suppress("UNUSED_PARAMETER") artistFallback: String? = null,
    ): Result<Pair<List<Song>, String?>> = Result.success(emptyList<Song>() to null)

    suspend fun artistPage(browseId: String): Result<com.music.rambox.data.model.ArtistPage> = runCatching {
        val id = browseId.substringAfterLast(':')
        val result = request(activeToken(), "/artists/$id/tracks?page=0&pageSize=50").obj("result")
            ?: throw IllegalStateException("Яндекс не вернул страницу исполнителя.")
        val songs = result.array("tracks").orEmpty().mapNotNull { it.asTrack() }
        val name = result.obj("artist")?.string("name") ?: result.string("name")
        com.music.rambox.data.model.ArtistPage(
            songs = songs,
            moreSongsBrowseId = null,
            sections = emptyList(),
            thumbnailUrl = result.obj("artist")?.artistCover(),
            name = name,
        )
    }

    suspend fun findArtistPageId(name: String): Result<String?> = search(name, SearchFilter.ARTISTS).map { rows ->
        (rows.firstOrNull() as? SearchResult.Browse)?.item?.browseId
    }

    suspend fun syncLikedIds(
        @Suppress("UNUSED_PARAMETER") token: String,
        @Suppress("UNUSED_PARAMETER") onIds: suspend (Set<String>) -> Unit,
    ) = Unit

     suspend fun createPlaylist(
        title: String,
        privacy: PlaylistPrivacy,
        videoIds: List<String> = emptyList(),
    ): Result<String> {
        if (videoIds.isNotEmpty()) {
            return Result.failure(UnsupportedOperationException("Перенос треков из внешних плейлистов пока не поддержан."))
        }
        return createPlaylistCore(title, privacy)
    }

    suspend fun renamePlaylist(playlistId: String, title: String): Result<Unit> = runCatching {
        val token = activeToken()
        val account = accountFor(token)
        val kind = playlistId.substringAfterLast(':')
        request(token, "/users/${account.uid}/playlists/$kind/name?value=${enc(title)}", "POST", "{}")
        Unit
    }

    suspend fun deletePlaylist(playlistId: String): Result<Unit> = runCatching {
        val token = activeToken()
        val account = accountFor(token)
        val kind = playlistId.substringAfterLast(':')
        request(token, "/users/${account.uid}/playlists/$kind/delete", "POST", "{}")
        Unit
    }

    suspend fun addToPlaylist(playlistId: String, videoIds: List<String>): Result<Map<String, String>> =
        Result.failure(UnsupportedOperationException("Редактирование плейлистов Яндекса добавим следующим этапом."))

    suspend fun removeFromPlaylist(playlistId: String, entries: List<Pair<String, String>>): Result<Unit> =
        Result.failure(UnsupportedOperationException("Удаление треков из плейлистов Яндекса добавим следующим этапом."))

    suspend fun setSubscribed(@Suppress("UNUSED_PARAMETER") channelId: String, @Suppress("UNUSED_PARAMETER") subscribed: Boolean): Result<Unit> =
        Result.failure(UnsupportedOperationException("Подписки на исполнителей пока не поддерживаются API-адаптером LUMEN."))

    suspend fun searchSuggestions(@Suppress("UNUSED_PARAMETER") input: String): Result<List<String>> =
        Result.success(emptyList())

    suspend fun searchTypeahead(input: String): Result<List<SearchResult>> = search(input, SearchFilter.ALL)

    suspend fun trackLinks(videoId: String): Result<Song> = track(videoId)

    suspend fun rate(videoId: String, status: com.music.rambox.data.model.LikeStatus): Result<Unit> =
        rate(videoId, status == com.music.rambox.data.model.LikeStatus.LIKE)

    fun isTrackId(value: String): Boolean = value.startsWith("ym:") && value.removePrefix("ym:").matches(Regex("\\d+"))

    private fun JsonElement.asTrack(): Song? {
        val obj = this as? JsonObject ?: return null
        val id = obj.string("id") ?: obj.string("realId") ?: return null
        val artists = obj.array("artists").orEmpty().mapNotNull { artist ->
            val name = artist.string("name") ?: return@mapNotNull null
            ArtistRef(name, artist.string("id"))
        }
        val albums = obj.array("albums").orEmpty()
        val album = albums.firstOrNull()
        val albumId = album?.string("id")
        val albumName = album?.string("title")
        val durationMs = obj.long("durationMs") ?: 0L
        val title = obj.string("title")?.takeIf(String::isNotBlank) ?: "Без названия"
        return Song(
            videoId = "ym:$id",
            title = title,
            artist = artists.joinToString(", ") { it.name }.ifBlank { "Неизвестный исполнитель" },
            thumbnailUrl = obj.coverUrl() ?: album?.coverUrl(),
            durationText = durationText(durationMs),
            artistId = artists.firstOrNull()?.browseId,
            artists = artists,
            albumId = albumId,
            albumName = albumName,
            isVideo = false,
            isVideoOrigin = false,
            isExplicit = obj.boolean("explicit"),
        )
    }

    private fun JsonObject.coverUrl(): String? {
        val raw = string("coverUri") ?: string("ogImage") ?: obj("cover")?.string("uri")
            ?: obj("cover")?.string("coverUri")
        return raw?.let { coverUrl(it, 600) }
    }

    private fun JsonObject.artistCover(): String? =
        obj("cover")?.string("uri")?.let { coverUrl(it, 300) }
            ?: string("coverUri")?.let { coverUrl(it, 300) }

    private fun coverUrl(raw: String, size: Int): String {
        val uri = if (raw.startsWith("http")) raw else "https://$raw"
        return uri.replace("%%", "${size}x$size")
    }

    private fun JsonObject.artistNames(): String =
        array("artists").orEmpty().mapNotNull { it.string("name") }.joinToString(", ")

    private fun yandexBrowseIdFromUrl(raw: String): String? {
        val withoutScheme = raw.substringAfter("yandexmusic://", raw)
        val path = runCatching { URI.create(withoutScheme).path }.getOrNull()
            ?: withoutScheme.substringBefore('?')
        val segments = path.trim('/').split('/')
        return when {
            segments.size >= 2 && segments[0] == "album" -> "ym:album:${segments[1]}"
            segments.size >= 2 && segments[0] == "artist" -> "ym:artist:${segments[1]}"
            segments.size >= 4 && segments[0] == "users" && segments[2] == "playlists" ->
                "ym:playlist:${segments[1]}:${segments[3]}"
            segments.size >= 2 && segments[0] == "tag" -> "ym:tag:${segments[1]}"
            else -> null
        }
    }

    private fun JsonElement?.obj(key: String): JsonObject? =
        (this as? JsonObject)?.get(key) as? JsonObject

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.array(key: String): List<JsonObject>? =
        (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }
    private fun JsonObject.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
    private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull
    private fun JsonObject.long(key: String): Long? = this[key]?.jsonPrimitive?.longOrNull
    private fun JsonObject.boolean(key: String): Boolean? =
        this[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()

    private fun JsonElement.string(key: String): String? = (this as? JsonObject)?.string(key)
    private fun JsonElement.int(key: String): Int? = (this as? JsonObject)?.int(key)

    private fun JsonObject.stringOrNumber(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun enc(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
    private fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun trackId(value: String): String = value.removePrefix("ym:").substringBefore(':').also {
        require(it.matches(Regex("\\d+"))) { "Некорректный ID трека Яндекс Музыки." }
    }

    private fun durationText(ms: Long): String? {
        if (ms <= 0L) return null
        val seconds = ms / 1_000
        return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
    }

    private fun durationSeconds(value: String): Int? {
        val parts = value.split(':').mapNotNull(String::toIntOrNull)
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3_600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun trustedYandexHost(host: String): Boolean =
        host == "yandex.net" || host.endsWith(".yandex.net") ||
            host == "yandex.ru" || host.endsWith(".yandex.ru")

    private const val STREAM_CACHE_TTL_MS = 10 * 60 * 1_000L
    private const val MAX_STREAM_CACHE_ENTRIES = 128
}
