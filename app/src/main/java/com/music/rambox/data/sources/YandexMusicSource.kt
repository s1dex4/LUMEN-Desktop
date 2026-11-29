package com.music.rambox.data.sources

import android.util.Base64
import com.music.rambox.data.lyrics.LyricLine
import com.music.rambox.data.model.Account
import com.music.rambox.data.model.ArtistRef
import com.music.rambox.data.model.BrowseItem
import com.music.rambox.data.model.BrowseType
import com.music.rambox.data.model.HomeFeed
import com.music.rambox.data.model.HomeShelf
import com.music.rambox.data.model.LibraryPage
import com.music.rambox.data.model.PlaylistPrivacy
import com.music.rambox.data.model.ShelfItem
import com.music.rambox.data.model.UserPlaylist
import com.music.rambox.data.model.SearchFilter
import com.music.rambox.data.model.SearchResult
import com.music.rambox.data.model.Song
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Yandex Music as a first-class catalogue and audio source.
 *
 * The OAuth token is stored in SourceConfig.baseUrl, which is persisted by
 * SourceRegistry through EncryptedPrefs. No token is written to ordinary
 * preferences, logs, or a request URL.
 */
class YandexMusicSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.YANDEX
    override val displayName: String get() = config.label.ifBlank { SourceKind.YANDEX.label }

    private val token: String get() = config.baseUrl.trim()

    override suspend fun health(): SourceHealth {
        if (token.length < MIN_TOKEN_LENGTH) {
            return SourceHealth.Rejected("Вставьте OAuth-токен Яндекс Музыки.")
        }
        return try {
            val account = YandexMusicApi.account(token)
            SourceHealth.Ok("Подключено: ${account.name}")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if ((failure as? YandexApiException)?.status in setOf(401, 403)) {
                SourceHealth.Rejected("Яндекс отклонил OAuth-токен. Проверьте его и сохраните снова.")
            } else {
                SourceHealth.Unreachable(failure.message ?: "Не удалось связаться с Яндекс Музыкой.")
            }
        }
    }

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
    ): List<Song> =
        searchResults(query, SearchFilter.SONGS).getOrDefault(emptyList())
            .mapNotNull { row ->
                when (row) {
                    is SearchResult.TopTrack -> row.song
                    is SearchResult.Track -> row.song
                    is SearchResult.Browse -> null
                }
            }
            .take(limit)

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        YandexMusicApi.stream(token, trackId, request)

    suspend fun lyrics(trackId: String): Result<List<LyricLine>> =
        YandexMusicApi.lyrics(token, trackId)

    suspend fun account(): Result<Account> = runCatching {
        val account = YandexMusicApi.account(token)
        Account(account.name, "Яндекс ID " + account.uid, null)
    }

    suspend fun home(): Result<HomeFeed> = YandexMusicApi.home(token, configId)

    suspend fun setWaveSettings(moodEnergy: String, diversity: String, language: String): Result<HomeFeed> =
        YandexMusicApi.setWaveSettings(token, configId, moodEnergy, diversity, language)

    suspend fun explore(browseId: String): Result<List<HomeShelf>> =
        YandexMusicApi.explore(token, configId, browseId)

    suspend fun radio(trackId: String): Result<List<Song>> =
        YandexMusicApi.myWave(token, configId, trackId)

    suspend fun homeRecentlyPlayed(): Result<HomeShelf?> = YandexMusicApi.history(token, configId).map { songs ->
        if (songs.isEmpty()) null else HomeShelf(
            title = "Недавно прослушано",
            items = songs.take(12).map { ShelfItem(it.title, it.artist, it.thumbnailUrl, it.videoId, null) },
        )
    }

    suspend fun history(): Result<List<Song>> = YandexMusicApi.history(token, configId)

    suspend fun library(): Result<LibraryPage> = YandexMusicApi.library(token, configId)

    suspend fun userPlaylists(): Result<List<UserPlaylist>> =
        library().map { page ->
            page.shelves.flatMap { shelf ->
                shelf.items.mapNotNull { item ->
                    val id = item.browseId?.takeIf { it.startsWith("ym:playlist:") } ?: return@mapNotNull null
                    UserPlaylist(
                        playlistId = id.substringAfterLast(':'),
                        title = item.title,
                        subtitle = item.subtitle,
                        thumbnailUrl = item.thumbnailUrl,
                        browseIdOverride = id,
                    )
                }
            }
        }

    suspend fun rate(trackId: String, liked: Boolean): Result<Unit> =
        YandexMusicApi.rate(token, trackId, liked)

    suspend fun createPlaylist(title: String, privacy: PlaylistPrivacy): Result<String> =
        YandexMusicApi.createPlaylist(token, title, privacy)

    suspend fun renamePlaylist(playlistId: String, title: String): Result<Unit> =
        YandexMusicApi.renamePlaylist(token, playlistId, title)

    suspend fun deletePlaylist(playlistId: String): Result<Unit> =
        YandexMusicApi.deletePlaylist(token, playlistId)

    /** Full mixed search, including artist, album and playlist cards. */
    suspend fun searchResults(query: String, filter: SearchFilter): Result<List<SearchResult>> =
        YandexMusicApi.search(token, configId, query, filter)

    /** First page of an artist, album or playlist opened from a Yandex search result. */
    suspend fun browse(browseId: String): Result<YandexCollection> =
        YandexMusicApi.browse(token, configId, browseId)

    companion object {
        private const val MIN_TOKEN_LENGTH = 20
    }
}

data class YandexCollection(
    val browseId: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String?,
    val type: BrowseType,
    val songs: List<Song>,
)

private data class YandexAccount(val uid: String, val name: String)
private class YandexApiException(val status: Int, message: String) : IllegalStateException(message)

/** Android/Ktor transport for the same Yandex Music API used by LUMEN Desktop. */
private object YandexMusicApi {
    private const val API = "https://api.music.yandex.net"
    private const val USER_AGENT = "LUMEN-Android/0.5"
    private const val STREAM_MD5_SALT = "XGRlBW9FXlekgbPrRHuSiA"
    private const val LYRICS_HMAC_KEY = "p93jhgh689SBReK6ghtw62"
    private const val MAX_LYRICS_BYTES = 100_000
    private const val MAX_QUERY_LENGTH = 100

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val client = HttpClient(OkHttp) {
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 12_000
            requestTimeoutMillis = 20_000
            socketTimeoutMillis = 20_000
        }
    }

    suspend fun account(token: String): YandexAccount {
        val result = apiRequest(token, "/account/status").obj("result")?.obj("account")
            ?: error("Яндекс не вернул данные аккаунта.")
        val uid = result.string("uid") ?: error("В аккаунте Яндекса отсутствует UID.")
        val name = result.string("display_name")
            ?: result.string("login")
            ?: result.string("fullName")
            ?: "Яндекс Музыка"
        return YandexAccount(uid, name)
    }

    private var rotorBatchId: String? = null

    suspend fun home(token: String, configId: String): Result<HomeFeed> = capture {
        val songs = myWave(token, configId, null).getOrThrow().take(36)
        HomeFeed(
            shelves = listOf(
                HomeShelf(
                    title = "Моя волна",
                    subtitle = "Персональные рекомендации Яндекс Музыки",
                    items = songs.map { ShelfItem(it.title, it.artist, it.thumbnailUrl, it.videoId, null) },
                ),
            ).filter { it.items.isNotEmpty() },
            continuation = null,
        )
    }

    suspend fun myWave(token: String, configId: String, seedTrackId: String?): Result<List<Song>> = capture {
        val params = buildString {
            append("settings2=true")
            seedTrackId?.let { append("&queue=").append(enc(trackId(it))) }
        }
        val root = apiRequest(token, "/rotor/station/user:onyourwave/tracks?$params")
        val result = root.obj("result") ?: error("Яндекс не вернул данные Моей волны.")
        rotorBatchId = result.string("batchId")
        result.array("sequence").orEmpty().mapNotNull { item ->
            (item.obj("track") ?: item).asTrack(configId)
        }
    }

    suspend fun history(token: String, configId: String): Result<List<Song>> = capture {
        val uid = account(token).uid
        val root = apiRequest(token, "/users/$uid/history")
        root.obj("result")?.array("tracks").orEmpty().mapNotNull { item ->
            (item.obj("track") ?: item).asTrack(configId)
        }
    }

    private suspend fun likedTracks(token: String, configId: String): List<Song> {
        val uid = account(token).uid
        val likesRoot = apiRequest(token, "/users/$uid/likes/tracks")
        val entries = likesRoot.obj("result")?.obj("library")?.elements("tracks").orEmpty()
        val ids = entries.mapNotNull { element ->
            val item = element as? JsonObject
            val idElement = item?.get("id") ?: element
            val nested = idElement as? JsonObject
            val rawId = when (idElement) {
                is JsonObject -> idElement.string("id")
                is JsonPrimitive -> idElement.contentOrNull
                else -> null
            }
            val albumId = nested?.string("albumId") ?: item?.string("albumId")
            if (!rawId.isNullOrBlank() && !albumId.isNullOrBlank()) "$rawId:$albumId" else rawId
        }.filter { it.substringBefore(':').matches(Regex("\\d+")) }.distinct()
        return ids.chunked(50).flatMap { batch ->
            val query = batch.joinToString(",") { trackId(it) }
            apiRequest(token, "/tracks?track-ids=${enc(query)}")
                .array("result").orEmpty().mapNotNull { it.asTrack(configId) }
        }
    }
    suspend fun library(token: String, configId: String): Result<LibraryPage> = capture {
        val uid = account(token).uid
        val liked = likedTracks(token, configId)
        val playlistsRoot = apiRequest(token, "/users/$uid/playlists/list")
        val playlists = playlistsRoot.array("result").orEmpty().mapNotNull { item ->
            val kind = item.string("kind") ?: return@mapNotNull null
            val count = item.int("trackCount") ?: 0
            ShelfItem(
                title = item.string("title") ?: "Плейлист",
                subtitle = "$count треков",
                thumbnailUrl = item.coverUrl(),
                videoId = null,
                browseId = "ym:playlist:$uid:$kind",
            )
        }
        val likedShelf = if (liked.isNotEmpty()) HomeShelf(
            title = "Мне нравится",
            items = listOf(
                ShelfItem(
                    title = "Понравившиеся треки",
                    subtitle = "${liked.size} треков",
                    thumbnailUrl = liked.firstOrNull()?.thumbnailUrl,
                    videoId = null,
                    browseId = "ym:liked:$uid",
                ),
            ),
        ) else null
        LibraryPage(
            likedSongs = liked,
            librarySongs = emptyList(),
            shelves = listOfNotNull(
                likedShelf,
                if (playlists.isNotEmpty()) HomeShelf("Плейлисты", playlists) else null,
            ),
        )
    }

    suspend fun createPlaylist(
        token: String,
        title: String,
        privacy: PlaylistPrivacy,
    ): Result<String> = capture {
        require(title.isNotBlank()) { "Введите название плейлиста." }
        val uid = account(token).uid
        val visibility = if (privacy == PlaylistPrivacy.PUBLIC) "public" else "private"
        val response = apiRequest(
            token,
            "/users/$uid/playlists/create?title=${enc(title)}&visibility=$visibility",
            method = HttpMethod.Post,
            body = "{}",
        )
        val kind = response.obj("result")?.string("kind")
            ?: error("Яндекс не вернул идентификатор нового плейлиста.")
        "ym:playlist:$uid:$kind"
    }

    suspend fun renamePlaylist(token: String, playlistId: String, title: String): Result<Unit> = capture {
        require(title.isNotBlank()) { "Введите название плейлиста." }
        val uid = account(token).uid
        apiRequest(
            token,
            "/users/$uid/playlists/${enc(playlistId)}/name?value=${enc(title)}",
            method = HttpMethod.Post,
            body = "{}",
        )
        Unit
    }

    suspend fun deletePlaylist(token: String, playlistId: String): Result<Unit> = capture {
        val uid = account(token).uid
        apiRequest(
            token,
            "/users/$uid/playlists/${enc(playlistId)}/delete",
            method = HttpMethod.Post,
            body = "{}",
        )
        Unit
    }

    suspend fun rate(token: String, rawTrackId: String, liked: Boolean): Result<Unit> = capture {
        val uid = account(token).uid
        val action = if (liked) "add" else "remove"
        apiRequest(
            token,
            "/users/$uid/likes/tracks/$action?trackId=${enc(trackId(rawTrackId))}",
            method = HttpMethod.Post,
            body = "{}",
        )
        Unit
    }

    suspend fun sendRadioFeedback(
        token: String,
        event: String,
        song: Song? = null,
        totalPlayedSeconds: Int? = null,
    ) {
        if (event !in setOf("radioStarted", "trackStarted", "trackFinished", "skip")) return
        runCatching {
            val batch = rotorBatchId?.let { "?batch-id=${enc(it)}" }.orEmpty()
            val rawTrackId = song?.videoId?.let { mediaId ->
                SourceRegistry.parseTrackKey(mediaId)?.second ?: mediaId
            }
            val fields = buildMap<String, JsonElement> {
                put("type", JsonPrimitive(event))
                put("timestamp", JsonPrimitive(System.currentTimeMillis()))
                rawTrackId?.let { put("trackId", JsonPrimitive(trackId(it))) }
                totalPlayedSeconds?.let {
                    put("totalPlayedSeconds", JsonPrimitive(it.coerceAtLeast(0)))
                }
            }
            apiRequest(
                token,
                "/rotor/station/user:onyourwave/feedback$batch",
                HttpMethod.Post,
                JsonObject(fields).toString(),
            )
        }
    }

    suspend fun search(
        token: String,
        configId: String,
        query: String,
        filter: SearchFilter,
    ): Result<List<SearchResult>> = capture {
        require(token.length >= 20) { "Сначала подключите Яндекс Музыку в настройках источников." }
        val term = query.trim().take(MAX_QUERY_LENGTH)
        if (term.length < 2) return@capture emptyList()
        val result = apiRequest(token, "/search?text=${enc(term)}&type=all&page=0").obj("result")
            ?: return@capture emptyList()

        val tracks = result.obj("tracks")?.array("results").orEmpty()
            .mapNotNull { it.asTrack(configId) }
        val artists = result.obj("artists")?.array("results").orEmpty().mapNotNull { item ->
            val id = item.string("id") ?: return@mapNotNull null
            BrowseItem(
                browseId = "ym:artist:$id",
                title = item.string("name") ?: "Исполнитель",
                subtitle = "Исполнитель",
                thumbnailUrl = item.artistCover(),
                type = BrowseType.ARTIST,
            )
        }
        val albums = result.obj("albums")?.array("results").orEmpty().mapNotNull { item ->
            val id = item.string("id") ?: return@mapNotNull null
            BrowseItem(
                browseId = "ym:album:$id",
                title = item.string("title") ?: "Альбом",
                subtitle = item.artistNames(),
                thumbnailUrl = item.coverUrl(),
                type = BrowseType.ALBUM,
            )
        }
        val accountUid = result.obj("account")?.string("uid")
        val playlists = result.obj("playlists")?.array("results").orEmpty().mapNotNull { item ->
            val kind = item.string("kind") ?: return@mapNotNull null
            val uid = item.obj("owner")?.string("uid") ?: accountUid ?: return@mapNotNull null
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
                SearchFilter.SONGS -> tracks.forEach { add(SearchResult.Track(it)) }
                // Yandex Music is audio-only; never surface a music track as a video result.
                SearchFilter.VIDEOS -> Unit
                SearchFilter.ARTISTS -> artists.forEach { add(SearchResult.Browse(it)) }
                SearchFilter.ALBUMS -> albums.forEach { add(SearchResult.Browse(it)) }
                SearchFilter.PLAYLISTS -> playlists.forEach { add(SearchResult.Browse(it)) }
            }
        }
    }

    suspend fun browse(token: String, configId: String, browseId: String): Result<YandexCollection> = capture {
        require(token.length >= 20) { "Сначала подключите Яндекс Музыку в настройках источников." }
        val parts = browseId.split(':')
        require(parts.size >= 3 && parts.firstOrNull() == "ym") { "Неизвестная ссылка Яндекс Музыки." }
        val kind = parts[1]
        val id = parts.last()
        if (kind == "liked") {
            val songs = likedTracks(token, configId)
            return@capture YandexCollection(
                browseId = browseId,
                title = "Мне нравится",
                subtitle = "${songs.size} треков",
                thumbnailUrl = songs.firstOrNull()?.thumbnailUrl,
                type = BrowseType.PLAYLIST,
                songs = songs,
            )
        }
        val result: JsonObject
        val rawTracks: List<JsonObject>
        val type: BrowseType

        when (kind) {
            "album" -> {
                result = apiRequest(token, "/albums/$id/with-tracks").obj("result") ?: JsonObject(emptyMap())
                rawTracks = (result["volumes"] as? JsonArray).orEmpty()
                    .flatMap { (it as? JsonArray).orEmpty() }
                    .mapNotNull { node ->
                        val obj = node as? JsonObject ?: return@mapNotNull null
                        obj.obj("track") ?: obj
                    }
                type = BrowseType.ALBUM
            }
            "artist" -> {
                result = apiRequest(token, "/artists/$id/tracks?page=0&pageSize=50").obj("result")
                    ?: JsonObject(emptyMap())
                rawTracks = result.array("tracks").orEmpty()
                type = BrowseType.ARTIST
            }
            "playlist" -> {
                require(parts.size == 4) { "Неверная ссылка на плейлист Яндекс Музыки." }
                val uid = parts[2]
                result = apiRequest(token, "/users/$uid/playlists/$id").obj("result") ?: JsonObject(emptyMap())
                rawTracks = result.array("tracks").orEmpty().mapNotNull { it.obj("track") ?: it }
                type = BrowseType.PLAYLIST
            }
            "generated" -> {
                val generated = apiRequest(token, "/playlists/personal/${enc(id)}").obj("result")
                    ?: error("Яндекс не вернул персональный плейлист.")
                if (generated.boolean("ready") == false) {
                    error("Яндекс ещё формирует эту персональную подборку. Попробуйте позже.")
                }
                result = generated.obj("data")
                    ?: error("Эта персональная подборка пока недоступна для аккаунта.")
                rawTracks = result.array("tracks").orEmpty().mapNotNull { it.obj("track") ?: it }
                type = BrowseType.PLAYLIST
            }
            else -> error("Этот тип страницы Яндекс Музыки не поддерживается.")
        }

        val songs = rawTracks.mapNotNull { it.asTrack(configId) }
        val title = when (kind) {
            "artist" -> result.obj("artist")?.string("name") ?: result.string("name")
            else -> result.string("title")
        } ?: "Коллекция"
        val subtitle = when (type) {
            BrowseType.ALBUM -> result.array("artists").orEmpty().mapNotNull { it.string("name") }.joinToString(", ")
            BrowseType.PLAYLIST -> "${songs.size} треков"
            BrowseType.ARTIST -> "Исполнитель"
            else -> ""
        }
        YandexCollection(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = result.coverUrl(),
            type = type,
            songs = songs,
        )
    }

    suspend fun setWaveSettings(
        token: String,
        configId: String,
        moodEnergy: String,
        diversity: String,
        language: String,
    ): Result<HomeFeed> = capture {
        require(moodEnergy in setOf("fun", "active", "calm", "sad", "all")) { "Неизвестное настроение Моей волны." }
        require(diversity in setOf("favorite", "popular", "discover", "default")) { "Неизвестный режим разнообразия Моей волны." }
        require(language in setOf("russian", "not-russian", "any")) { "Неизвестный языковой режим Моей волны." }
        val payload = JsonObject(
            mapOf(
                "moodEnergy" to JsonPrimitive(moodEnergy),
                "diversity" to JsonPrimitive(diversity),
                "language" to JsonPrimitive(language),
                "type" to JsonPrimitive("rotor"),
            ),
        ).toString()
        apiRequest(
            token,
            "/rotor/station/user:onyourwave/settings3",
            method = HttpMethod.Post,
            body = payload,
        )
        val songs = myWave(token, configId, null).getOrThrow().take(36)
        HomeFeed(
            shelves = listOf(
                HomeShelf(
                    title = "Моя волна",
                    subtitle = "Персональные рекомендации Яндекс Музыки",
                    items = songs.map { ShelfItem(it.title, it.artist, it.thumbnailUrl, it.videoId, null) },
                ),
            ).filter { it.items.isNotEmpty() },
            continuation = null,
        )
    }

    /**
     * Yandex generated playlists have their own endpoint and identifier:
     * "daily", "missedLikes", "recentTracks", "neverHeard", and "podcasts".
     * They are not ordinary numeric user playlists.
     */
    private suspend fun personalPlaylistShelf(
        token: String,
        kind: String,
        fallbackTitle: String,
    ): HomeShelf {
        val generated = apiRequest(token, "/playlists/personal/${enc(kind)}").obj("result")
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

    suspend fun explore(token: String, configId: String, browseId: String): Result<List<HomeShelf>> = capture {
        when (browseId) {
            "ym:explore:hits", "ym:explore:radio", "ym:explore:world" -> {
                val chartType = if (browseId == "ym:explore:world") "world" else "russia"
                val result = apiRequest(token, "/landing3/chart/$chartType").obj("result")
                    ?: error("Яндекс не вернул чарт.")
                val chart = result.obj("chart") ?: result
                val songs = chart.array("tracks").orEmpty().mapNotNull { row ->
                    (row.obj("track") ?: row).asTrack(configId)
                }
                require(songs.isNotEmpty()) { "Яндекс пока не вернул треки чарта." }
                val radio = browseId.endsWith(":radio")
                val world = browseId.endsWith(":world")
                listOf(
                    HomeShelf(
                        title = when {
                            radio -> "Радио по трекам"
                            world -> "Мировой чарт"
                            else -> "Хиты"
                        },
                        subtitle = when {
                            radio -> "Выбери песню — запустим персональную волну от неё"
                            world -> "Популярные треки со всего мира"
                            else -> "Чарт Яндекс Музыки"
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
            "ym:explore:recommendations" -> {
                val landing = apiRequest(
                    token,
                    "/landing3?blocks=personalplaylists,playlists,albums,new-playlists,new-releases&eitherUserId=10254713668400548221",
                ).obj("result") ?: error("Яндекс не вернул рекомендации.")
                landing.array("blocks").orEmpty().mapNotNull { block ->
                    val title = block.string("title")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                    val items = block.array("entities").orEmpty().mapNotNull { entity ->
                        val data = entity.obj("data") ?: return@mapNotNull null
                        when (entity.string("type")) {
                            "personal-playlist" -> {
                                val playlist = data.obj("data") ?: return@mapNotNull null
                                val generatedType = data.string("type") ?: return@mapNotNull null
                                val personalId = when (generatedType) {
                                    "playlistOfTheDay" -> "daily"
                                    else -> generatedType
                                }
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
                                val uid = data.string("uid") ?: return@mapNotNull null
                                val kind = data.string("kind") ?: return@mapNotNull null
                                ShelfItem(
                                    title = data.string("title") ?: "Плейлист",
                                    subtitle = "${data.int("trackCount") ?: 0} треков",
                                    thumbnailUrl = data.coverUrl(),
                                    videoId = null,
                                    browseId = "ym:playlist:$uid:$kind",
                                )
                            }
                            "album" -> {
                                val albumId = data.string("id") ?: return@mapNotNull null
                                ShelfItem(
                                    title = data.string("title") ?: "Альбом",
                                    subtitle = data.artistNames(),
                                    thumbnailUrl = data.coverUrl(),
                                    videoId = null,
                                    browseId = "ym:album:$albumId",
                                )
                            }
                            else -> null
                        }
                    }
                    if (items.isEmpty()) null else HomeShelf(title, items)
                }
            }
            "ym:explore:trends" -> {
                val block = apiRequest(token, "/landing3/new-releases").obj("result")
                    ?: error("Яндекс не вернул новые релизы.")
                val albumIds = block.elements("newReleases").orEmpty()
                    .mapNotNull { it.jsonPrimitive.contentOrNull }
                    .filter { it.matches(Regex("\\d+")) }.distinct().take(24)
                val albums = albumIds.mapNotNull { albumId ->
                    val album = runCatching { apiRequest(token, "/albums/$albumId/with-tracks").obj("result") }
                        .getOrNull() ?: return@mapNotNull null
                    ShelfItem(
                        title = album.string("title") ?: "Новый релиз",
                        subtitle = album.artistNames(),
                        thumbnailUrl = album.coverUrl(),
                        videoId = null,
                        browseId = "ym:album:$albumId",
                    )
                }
                listOf(HomeShelf("Тренды и новые релизы", albums))
            }
            "ym:explore:playlists" -> {
                val block = apiRequest(token, "/landing3/new-playlists").obj("result")
                    ?: error("Яндекс не вернул новые плейлисты.")
                val playlists = block.elements("newPlaylists").orEmpty().mapNotNull { entry ->
                    val row = entry as? JsonObject ?: return@mapNotNull null
                    val uid = row.string("uid") ?: return@mapNotNull null
                    val kind = row.string("kind") ?: return@mapNotNull null
                    val playlist = runCatching { apiRequest(token, "/users/$uid/playlists/$kind").obj("result") }
                        .getOrNull() ?: return@mapNotNull null
                    ShelfItem(
                        title = playlist.string("title") ?: "Плейлист",
                        subtitle = "${playlist.int("trackCount") ?: 0} треков",
                        thumbnailUrl = playlist.coverUrl(),
                        videoId = null,
                        browseId = "ym:playlist:$uid:$kind",
                    )
                }
                listOf(HomeShelf("Новые плейлисты", playlists))
            }
            else -> error("Неизвестный раздел Explore Яндекс Музыки.")
        }.filter { it.items.isNotEmpty() }
    }
    suspend fun lyrics(token: String, rawTrackId: String): Result<List<LyricLine>> = capture {
        require(token.length >= 20) { "Сначала подключите Яндекс Музыку в настройках источников." }
        val id = trackId(rawTrackId)
        var lastFailure: Throwable? = null
        for (format in listOf("LRC", "TEXT")) {
            try {
                val timestamp = System.currentTimeMillis() / 1_000L
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(LYRICS_HMAC_KEY.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
                val signature = Base64.encodeToString(
                    mac.doFinal("$id$timestamp".toByteArray(StandardCharsets.UTF_8)),
                    Base64.NO_WRAP,
                )
                val root = apiRequest(
                    token,
                    "/tracks/$id/lyrics?format=$format&timeStamp=$timestamp&sign=${enc(signature)}",
                )
                val result = root.obj("result") ?: JsonObject(emptyMap())
                var raw = result.string("lyrics").orEmpty()
                val download = result.string("downloadUrl")
                    ?: result.obj("downloadUrl")?.string("url")
                if (raw.isBlank() && !download.isNullOrBlank()) {
                    val uri = URI.create(download)
                    require(uri.scheme == "https" && trustedYandexHost(uri.host.orEmpty())) {
                        "Яндекс вернул небезопасную ссылку на текст песни."
                    }
                    val response = client.request(download) {
                        method = HttpMethod.Get
                        header("User-Agent", USER_AGENT)
                    }
                    if (response.status.value !in 200..299) {
                        throw YandexApiException(response.status.value, "Не удалось скачать текст песни из Яндекса.")
                    }
                    raw = response.bodyAsText()
                }
                raw = raw.take(MAX_LYRICS_BYTES).trim()
                val lines = parseLyrics(raw, format)
                if (lines.isNotEmpty()) return@capture lines
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if ((failure as? YandexApiException)?.status in setOf(401, 403)) throw failure
                lastFailure = failure
            }
        }
        throw lastFailure ?: IllegalStateException("Для этой композиции нет текста в Яндекс Музыке.")
    }

    private fun parseLyrics(raw: String, format: String): List<LyricLine> {
        val lines = raw.lines().map(String::trim).filter(String::isNotBlank)
        if (format == "TEXT") return lines.map { LyricLine(0L, it) }
        val regex = Regex("""^\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?](.*)$""")
        return lines.flatMap { line ->
            regex.findAll(line).mapNotNull { match ->
                val minute = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                val second = match.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                val fraction = match.groupValues[3].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                val text = match.groupValues[4].trim()
                LyricLine((minute * 60L + second) * 1_000L + fraction, text)
            }.toList()
        }.sortedBy(LyricLine::timeMs)
    }

    suspend fun stream(token: String, rawTrackId: String, request: StreamRequest): SourceStream? {
        require(token.length >= 20) { "Сначала подключите Яндекс Музыку в настройках источников." }
        val id = trackId(rawTrackId)
        val root = apiRequest(token, "/tracks/$id/download-info?can_use_streaming=true")
        val variants = root.array("result").orEmpty()
        val available = variants.filter { it.string("downloadInfoUrl")?.isNotBlank() == true }
        val maxKbps = when (request) {
            is StreamRequest.Capped -> request.maxKbps
            StreamRequest.Best, StreamRequest.Lossless -> Int.MAX_VALUE
        }
        val withinCeiling = if (maxKbps == Int.MAX_VALUE) available else available.filter {
            (it.int("bitrateInKbps") ?: Int.MAX_VALUE) <= maxKbps
        }
        val variant = withinCeiling.sortedWith(
            compareByDescending<JsonObject> { it.string("codec") == "mp3" }
                .thenByDescending { it.int("bitrateInKbps") ?: 0 },
        ).firstOrNull() ?: return null

        val manifestUrl = variant.string("downloadInfoUrl") ?: return null
        val manifestUri = URI.create(manifestUrl)
        require(manifestUri.scheme == "https" && trustedYandexHost(manifestUri.host.orEmpty())) {
            "Яндекс вернул небезопасный адрес аудиопотока."
        }
        val manifestResponse = client.request(manifestUrl) {
            method = HttpMethod.Get
            header("User-Agent", USER_AGENT)
        }
        if (manifestResponse.status.value !in 200..299) {
            throw YandexApiException(manifestResponse.status.value, "Не удалось получить аудиоманифест Яндекса.")
        }
        val xml = manifestResponse.bodyAsText()
        fun tag(name: String): String = Regex("<$name>([^<]+)</$name>")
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
        val duration = variant.int("durationInMs")?.div(1_000)
        return SourceStream(
            url = "https://$host/get-mp3/$signature/$timestamp$path",
            format = StreamFormat(
                codec = variant.string("codec") ?: "mp3",
                kbps = variant.int("bitrateInKbps"),
            ),
            durationSec = duration,
        )
    }

    private suspend fun apiRequest(
        token: String,
        endpoint: String,
        method: HttpMethod = HttpMethod.Get,
        body: String? = null,
    ): JsonObject {
        val response = client.request("$API$endpoint") {
            this.method = method
            header("Authorization", "OAuth $token")
            header("User-Agent", USER_AGENT)
            accept(ContentType.Application.Json)
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
        val bodyText = response.bodyAsText()
        if (response.status.value !in 200..299) {
            throw YandexApiException(response.status.value, apiError(bodyText, response.status.value))
        }
        val root = runCatching { json.parseToJsonElement(bodyText).jsonObject }.getOrNull()
            ?: error("Яндекс вернул некорректный JSON.")
        val apiError = root.obj("error")
        if (apiError != null) {
            throw IllegalStateException(apiError.string("message") ?: apiError.string("name") ?: "Ошибка API Яндекс Музыки.")
        }
        return root
    }

    private fun apiError(body: String, status: Int): String {
        val message = runCatching { json.parseToJsonElement(body).jsonObject.obj("error")?.string("message") }.getOrNull()
        return message ?: when (status) {
            401, 403 -> "Яндекс отклонил OAuth-токен. Проверьте авторизацию."
            404 -> "Яндекс не нашёл запрошенную композицию."
            429 -> "Яндекс временно ограничил частоту запросов. Попробуйте позже."
            else -> "Яндекс Музыка вернула HTTP $status."
        }
    }

    private fun JsonObject.asTrack(configId: String): Song? {
        val id = string("id") ?: string("realId") ?: return null
        if (!id.matches(Regex("\\d+"))) return null
        val artistRefs = array("artists").orEmpty().mapNotNull { artist ->
            val name = artist.string("name") ?: return@mapNotNull null
            val artistId = artist.string("id")
            ArtistRef(name, artistId?.let { "ym:artist:$it" })
        }
        val firstAlbum = array("albums").orEmpty().firstOrNull()
        val albumId = firstAlbum?.string("id")
        val durationMs = long("durationMs") ?: 0L
        val title = string("title")?.takeIf(String::isNotBlank) ?: "Без названия"
        return Song(
            videoId = SourceRegistry.trackKey(configId, id),
            title = title,
            artist = artistRefs.joinToString(", ") { it.name }.ifBlank { "Неизвестный исполнитель" },
            thumbnailUrl = coverUrl() ?: firstAlbum?.coverUrl(),
            durationText = durationMs.takeIf { it > 0L }?.let(::durationText),
            artistId = artistRefs.firstOrNull()?.browseId,
            artists = artistRefs,
            albumId = albumId?.let { "ym:album:$it" },
            albumName = firstAlbum?.string("title"),
            isVideo = false,
            isVideoOrigin = false,
            isExplicit = boolean("explicit"),
        )
    }

    private fun JsonObject.coverUrl(): String? {
        val raw = string("coverUri") ?: string("ogImage") ?: obj("cover")?.string("uri")
            ?: obj("cover")?.string("coverUri")
        return raw?.let { makeCoverUrl(it, 600) }
    }

    private fun JsonObject.artistCover(): String? =
        obj("cover")?.string("uri")?.let { makeCoverUrl(it, 300) }
            ?: string("coverUri")?.let { makeCoverUrl(it, 300) }

    private fun JsonObject.artistNames(): String =
        array("artists").orEmpty().mapNotNull { it.string("name") }.joinToString(", ")

    private fun makeCoverUrl(raw: String, size: Int): String {
        val uri = if (raw.startsWith("http")) raw else "https://$raw"
        return uri.replace("%%", "${size}x$size")
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.array(key: String): List<JsonObject>? =
        (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }
    private fun JsonObject.elements(key: String): List<JsonElement>? =
        (this[key] as? JsonArray)?.toList()
    private fun JsonObject.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
    private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull
    private fun JsonObject.long(key: String): Long? = this[key]?.jsonPrimitive?.longOrNull
    private fun JsonObject.boolean(key: String): Boolean? =
        this[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
    private fun JsonElement.obj(key: String): JsonObject? = (this as? JsonObject)?.obj(key)
    private fun JsonElement.string(key: String): String? = (this as? JsonObject)?.string(key)

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun trackId(value: String): String = value.removePrefix("ym:").substringBefore(':').also {
        require(it.matches(Regex("\\d+"))) { "Некорректный ID трека Яндекс Музыки." }
    }

    private fun durationText(ms: Long): String {
        val seconds = ms / 1_000
        return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
    }

    private fun trustedYandexHost(host: String): Boolean =
        host == "yandex.net" || host.endsWith(".yandex.net") ||
            host == "yandex.ru" || host.endsWith(".yandex.ru")

    private suspend fun <T> capture(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Result.failure(failure)
        }
}
