package com.music.rambox.desktop

import com.music.rambox.data.model.ArtistRef
import com.music.rambox.data.model.ArtistPage
import com.music.rambox.data.model.HomeFeed
import com.music.rambox.data.model.HomeShelf
import com.music.rambox.data.model.LibraryPage
import com.music.rambox.data.model.LikeStatus
import com.music.rambox.data.model.PlaylistPrivacy
import com.music.rambox.data.model.ShelfItem
import kotlinx.serialization.json.JsonPrimitive
import com.music.rambox.data.model.BrowseItem
import com.music.rambox.data.model.BrowseType
import com.music.rambox.data.model.SearchFilter
import com.music.rambox.data.model.SearchResult
import com.music.rambox.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * LUMEN's Yandex Music transport.
 *
 * Tokens are kept in Windows DPAPI or the Linux Secret Service, never in the
 * repository or an unencrypted preferences value. The API is unofficial and
 * undocumented, so response parsing is deliberately defensive.
 */
internal object YandexMusicClient {
    private const val BASE_URL = "https://api.music.yandex.net"
    private const val TOKEN_KEY = "yandex_music_token_dpapi_v1"
    private const val SECRET_LABEL = "LUMEN Yandex Music"
    private const val LYRICS_SIGN_KEY = "p93jhgh689SBReK6ghtw62"
    private const val MP3_SIGN_KEY = "XGRlBW9FXlekgbPrRHuSiA"
    private const val USER_AGENT = "LUMEN Desktop/1.0"
    private const val SECRET_ACCOUNT = "yandex-music"
    // Public OAuth Device Flow credentials used by Yandex Music Android clients.
    private const val OAUTH_CLIENT_ID = "23cabbbdc6cd418abb4b39c32c41195d"
    private const val OAUTH_CLIENT_SECRET = "53bc75238f0c4d08a118e51fe9203300"
    private const val OAUTH_BASE_URL = "https://oauth.yandex.ru"

    private val persistence get() = DesktopPersistence()
    private val json = Json { ignoreUnknownKeys = true }
    private val waveBatchByTrack = ConcurrentHashMap<String, String>()
    private val waveSessionByTrack = ConcurrentHashMap<String, String>()
    private val waveStartedSessions = ConcurrentHashMap.newKeySet<String>()
    private val waveSessions = ConcurrentHashMap<String, WaveSessionContext>()
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    data class Account(val uid: String, val login: String, val displayName: String)

    data class DeviceAuthorization(
        val deviceCode: String,
        val userCode: String,
        val verificationUrl: String,
        val expiresInSeconds: Int,
        val intervalSeconds: Int,
    )

    data class DevicePoll(
        val account: Account? = null,
        val slowDownSeconds: Int = 0,
    )

    data class WaveBatch(
        val songs: List<Song>,
        val batchId: String?,
        val sessionId: String? = null,
    )

    private data class WaveSessionContext(
        val id: String,
        @Volatile var batchId: String?,
        @Volatile var initialSequence: List<JsonElement> = emptyList(),
        val playedTrackIds: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
    )

    fun isConnected(): Boolean = tokenOrNull() != null

    /** Starts Yandex OAuth Device Flow and returns the short code shown to the user. */
    suspend fun requestDeviceAuthorization(): Result<DeviceAuthorization> = runCatching {
        val fields = mapOf(
            "client_id" to OAUTH_CLIENT_ID,
            "device_id" to UUID.randomUUID().toString().replace("-", "").take(10),
            "device_name" to "LUMEN Desktop",
        )
        val response = oauthPost("/device/code", fields)
        if (response.statusCode() !in 200..299) error(oauthError(response.body(), response.statusCode()))
        val body = json.parseToJsonElement(response.body()).objectOrEmpty()
        val verificationUrl = body.string("verification_url") ?: "https://oauth.yandex.ru/authorize/device"
        val verificationUri = URI.create(verificationUrl)
        require(
            verificationUri.scheme.equals("https", ignoreCase = true) &&
                verificationUri.host?.lowercase() in setOf("oauth.yandex.ru", "passport.yandex.ru")
        ) { "Яндекс вернул неподдерживаемый адрес подтверждения OAuth." }
        DeviceAuthorization(
            deviceCode = body.string("device_code") ?: error("Яндекс не вернул код устройства."),
            userCode = body.string("user_code") ?: error("Яндекс не вернул код подтверждения."),
            verificationUrl = verificationUrl,
            expiresInSeconds = body["expires_in"]?.jsonPrimitive?.intOrNull ?: 300,
            intervalSeconds = body["interval"]?.jsonPrimitive?.intOrNull ?: 5,
        )
    }

    /** Polls Device Flow once; slow_down carries the required interval increase. */
    suspend fun pollDeviceAuthorization(deviceCode: String): Result<DevicePoll> = runCatching {
        val response = oauthPost(
            "/token",
            mapOf(
                "grant_type" to "device_code",
                "code" to deviceCode,
                "client_id" to OAUTH_CLIENT_ID,
                "client_secret" to OAUTH_CLIENT_SECRET,
            ),
        )
        val payload = runCatching { json.parseToJsonElement(response.body()).objectOrEmpty() }.getOrNull()
        if (response.statusCode() !in 200..299) {
            val errorCode = payload?.string("error").orEmpty()
            if (errorCode == "authorization_pending") return@runCatching DevicePoll()
            if (errorCode == "slow_down") return@runCatching DevicePoll(slowDownSeconds = 5)
            error(payload?.string("error_description") ?: oauthError(response.body(), response.statusCode()))
        }
        val accessToken = payload?.string("access_token")?.takeIf(String::isNotBlank)
            ?: error("Яндекс не вернул OAuth-токен.")
        val account = accountStatus(accessToken)
        storeToken(accessToken)
        DevicePoll(account = account)
    }

    private suspend fun oauthPost(path: String, fields: Map<String, String>): HttpResponse<String> =
        withContext(Dispatchers.IO) {
            val body = fields.entries.joinToString("&") { (key, value) ->
                "${encode(key)}=${encode(value)}"
            }
            val request = HttpRequest.newBuilder(URI.create(OAUTH_BASE_URL + path))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("User-Agent", USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build()
            http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        }

    private fun oauthError(body: String, status: Int): String {
        val parsed = runCatching { json.parseToJsonElement(body).objectOrEmpty() }.getOrNull()
        val description = parsed?.string("error_description") ?: parsed?.string("error")
        return description?.takeIf(String::isNotBlank)
            ?: "Яндекс OAuth вернул HTTP $status."
    }

    /**
     * Checks a user-supplied OAuth token before keeping it. Saving is OS-backed:
     * DPAPI on Windows and Secret Service on Linux.
     */
    suspend fun connect(token: String): Result<Account> = runCatching {
        val clean = token.trim()
        require(clean.length >= 20) { "Токен Яндекс Музыки выглядит слишком коротким." }
        val account = accountStatus(clean)
        storeToken(clean)
        account
    }

    fun disconnect() {
        persistence.saveString(TOKEN_KEY, "")
        if (DesktopPlatform.isLinux) {
            DesktopSecretStore.remove(secretAttributes())
        }
        waveBatchByTrack.clear()
        waveSessionByTrack.clear()
        waveStartedSessions.clear()
        waveSessions.clear()
    }

    suspend fun validateSavedToken(): Result<Account> = runCatching {
        accountStatus(tokenOrNull() ?: error("Сначала подключи Яндекс Музыку."))
    }

    suspend fun search(
        query: String,
        filter: SearchFilter = SearchFilter.SONGS,
    ): Result<List<SearchResult>> = runCatching {
        require(query.isNotBlank()) { "Поисковый запрос пуст." }
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки в настройках LUMEN.")
        val type = when (filter) {
            SearchFilter.ARTISTS -> "artist"
            SearchFilter.ALBUMS -> "album"
            SearchFilter.PLAYLISTS -> "playlist"
            SearchFilter.ALL -> "all"
            SearchFilter.VIDEOS, SearchFilter.SONGS -> "track"
        }
        val response = apiJson(
            token,
            "/search?text=${encode(query.trim())}&type=$type&page=0&nocorrect=false",
        ).objectOrEmpty()
        val result = response["result"].objectOrEmpty()
        buildList {
            if (filter == SearchFilter.ALL) {
                addAll(trackResults(result["tracks"]).map { SearchResult.Track(it) })
                addAll(browseResults(result["albums"], BrowseType.ALBUM, "album"))
                addAll(browseResults(result["artists"], BrowseType.ARTIST, "artist"))
                addAll(browseResults(result["playlists"], BrowseType.PLAYLIST, "playlist"))
            } else if (type == "track") {
                addAll(trackResults(result["tracks"]).map { SearchResult.Track(it) })
            } else {
                val browseType = when (type) {
                    "artist" -> BrowseType.ARTIST
                    "album" -> BrowseType.ALBUM
                    else -> BrowseType.PLAYLIST
                }
                addAll(browseResults(result[type + "s"], browseType, type))
            }
        }
    }

    /** The home feed is built around the account's personalised My Wave station. */
    suspend fun home(): Result<HomeFeed> = myWave().map { batch ->
        HomeFeed(
            shelves = listOf(
                HomeShelf(
                    title = "Моя волна",
                    subtitle = "Персональное радио Яндекс Музыки",
                    items = batch.songs.map { song ->
                        ShelfItem(song.title, song.artist, song.thumbnailUrl, song.videoId, null)
                    },
                    moreBrowseId = "yandex:wave",
                ),
            ),
            continuation = batch.songs.lastOrNull()?.videoId,
        )
    }

    /** Fetch the next My Wave batch using the last song as the queue cursor. */
    suspend fun moreHome(lastTrackId: String): Result<HomeFeed> = myWave(lastTrackId).map { batch ->
        HomeFeed(
            shelves = listOf(
                HomeShelf(
                    title = "Моя волна",
                    subtitle = "Продолжение персонального радио",
                    items = batch.songs.map { song ->
                        ShelfItem(song.title, song.artist, song.thumbnailUrl, song.videoId, null)
                    },
                    moreBrowseId = "yandex:wave",
                ),
            ),
            continuation = batch.songs.lastOrNull()?.videoId,
        )
    }

    /** Liked Music and the account's saved playlists. */
    suspend fun library(): Result<LibraryPage> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        val account = accountStatus(token)
        val likes = apiJson(token, "/users/${account.uid}/likes/tracks")
            .objectOrEmpty()["result"].objectOrEmpty()
            .getValueOrNull("library").objectOrEmpty()["tracks"].arrayOrEmpty()
        val ids = likes.mapNotNull { item ->
            val value = item.objectOrEmpty()
            val id = value.string("id") ?: (item as? JsonPrimitive)?.contentOrNull
            val albumId = value.string("albumId")
            when {
                id.isNullOrBlank() -> null
                albumId.isNullOrBlank() -> id
                else -> "$id:$albumId"
            }
        }.distinct()
        val likedSongs = tracks(ids).getOrThrow()

        val playlists = apiJson(token, "/users/${account.uid}/playlists/list")
            .objectOrEmpty()["result"].arrayOrEmpty()
        val playlistItems = playlists.mapNotNull { item ->
            val value = item.objectOrEmpty()
            val id = value.string("kind") ?: return@mapNotNull null
            ShelfItem(
                title = value.string("title") ?: "Без названия",
                subtitle = value.int("trackCount")?.let { "$it треков" }.orEmpty(),
                thumbnailUrl = cover(value),
                videoId = null,
                browseId = "yandex:playlist:$id",
            )
        }
        LibraryPage(
            likedSongs = likedSongs,
            librarySongs = emptyList(),
            shelves = if (playlistItems.isEmpty()) emptyList() else listOf(
                HomeShelf(title = "Плейлисты", items = playlistItems),
            ),
            likedContinuation = null,
        )
    }

    /** Opens albums, playlists, artists and the My Wave collection. */
    suspend fun browse(
        browseId: String,
        fallback: BrowseItem? = null,
    ): Result<DesktopCollection> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        val parts = browseId.removePrefix("yandex:").split(':', limit = 2)
        val kind = parts.firstOrNull().orEmpty()
        val id = parts.getOrNull(1).orEmpty()
        require(kind == "wave" || id.isNotBlank()) { "Неизвестный адрес страницы Яндекс Музыки." }
        when (kind) {
            "wave" -> {
                val batch = myWave().getOrThrow()
                DesktopCollection(
                    browseId = browseId,
                    title = "Моя волна",
                    subtitle = "Персональное радио Яндекс Музыки",
                    thumbnailUrl = batch.songs.firstOrNull()?.thumbnailUrl,
                    type = BrowseType.PLAYLIST,
                    songs = batch.songs,
                    continuation = batch.songs.lastOrNull()?.videoId,
                )
            }
            "album" -> {
                val result = apiJson(token, "/albums/$id/with-tracks")
                    .objectOrEmpty()["result"].objectOrEmpty()
                val volumes = result["volumes"].arrayOrEmpty()
                val songs = volumes.flatMap { it.arrayOrEmpty() }.mapNotNull(::song)
                val album = result["album"].objectOrEmpty().let { if (it.isEmpty()) result else it }
                DesktopCollection(
                    browseId = browseId,
                    title = album.string("title") ?: fallback?.title ?: "Альбом",
                    subtitle = album["artists"].arrayOrEmpty().mapNotNull {
                        it.objectOrEmpty().string("name")
                    }.joinToString(", ").ifBlank { fallback?.subtitle.orEmpty() },
                    thumbnailUrl = cover(album) ?: fallback?.thumbnailUrl,
                    type = BrowseType.ALBUM,
                    songs = songs,
                )
            }
            "playlist" -> {
                val account = accountStatus(token)
                val result = apiJson(token, "/users/${account.uid}/playlists/$id")
                    .objectOrEmpty()["result"].objectOrEmpty()
                val songs = result["tracks"].arrayOrEmpty().mapIndexedNotNull { index, item ->
                    val value = item.objectOrEmpty()
                    val track = song(value["track"] ?: item) ?: return@mapIndexedNotNull null
                    track.copy(setVideoId = (value.int("originalIndex") ?: index).toString())
                }
                DesktopCollection(
                    browseId = browseId,
                    title = result.string("title") ?: fallback?.title ?: "Плейлист",
                    subtitle = result.int("trackCount")?.let { "$it треков" } ?: fallback?.subtitle.orEmpty(),
                    thumbnailUrl = cover(result) ?: fallback?.thumbnailUrl,
                    type = BrowseType.PLAYLIST,
                    songs = songs,
                    owned = result["owner"].objectOrEmpty().string("uid") == account.uid,
                )
            }
            "artist" -> {
                val result = apiJson(token, "/artists/$id/tracks?page=0")
                    .objectOrEmpty()["result"].objectOrEmpty()
                val songs = result["tracks"].arrayOrEmpty().mapNotNull(::song)
                val artist = result["artist"].objectOrEmpty()
                DesktopCollection(
                    browseId = browseId,
                    title = artist.string("name") ?: fallback?.title ?: "Исполнитель",
                    subtitle = "Исполнитель Яндекс Музыки",
                    thumbnailUrl = cover(artist) ?: fallback?.thumbnailUrl,
                    type = BrowseType.ARTIST,
                    songs = songs,
                )
            }
            else -> error("Этот тип страницы пока не поддерживается.")
        }
    }

    suspend fun artistPage(browseId: String): Result<ArtistPage> =
        browse(browseId).map { collection ->
            ArtistPage(
                songs = collection.songs,
                moreSongsBrowseId = null,
                sections = emptyList(),
                thumbnailUrl = collection.thumbnailUrl,
                name = collection.title,
            )
        }

    suspend fun rate(videoId: String, status: LikeStatus): Result<Unit> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        val uid = accountStatus(token).uid
        val id = trackIdFromValue(videoId)
        val endpoint = when (status) {
            LikeStatus.LIKE -> "/users/$uid/likes/tracks/add-multiple"
            LikeStatus.DISLIKE -> "/users/$uid/dislikes/tracks/add-multiple"
            LikeStatus.INDIFFERENT -> "/users/$uid/likes/tracks/remove"
        }
        apiForm(token, endpoint, mapOf("track-ids" to id))
        Unit
    }

    suspend fun createPlaylist(
        title: String,
        privacy: PlaylistPrivacy,
        videoIds: List<String> = emptyList(),
    ): Result<String> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        val uid = accountStatus(token).uid
        require(title.isNotBlank()) { "Название плейлиста не может быть пустым." }
        val visibility = if (privacy == PlaylistPrivacy.PUBLIC) "public" else "private"
        val response = apiForm(
            token,
            "/users/$uid/playlists/create",
            mapOf("title" to title.trim(), "visibility" to visibility),
        )
        val result = json.parseToJsonElement(response).objectOrEmpty()["result"].objectOrEmpty()
        val kind = result.string("kind") ?: error("Яндекс не вернул ID созданного плейлиста.")
        if (videoIds.isNotEmpty()) addToPlaylistInternal(token, uid, kind, videoIds)
        kind
    }

    suspend fun deletePlaylist(playlistId: String): Result<Unit> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        val uid = accountStatus(token).uid
        apiForm(token, "/users/$uid/playlists/$playlistId/delete", emptyMap())
        Unit
    }

    suspend fun renamePlaylist(playlistId: String, title: String): Result<Unit> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        val uid = accountStatus(token).uid
        require(title.isNotBlank()) { "Название плейлиста не может быть пустым." }
        apiForm(
            token,
            "/users/$uid/playlists/$playlistId/name",
            mapOf("value" to title.trim()),
        )
        Unit
    }

    suspend fun addToPlaylist(playlistId: String, videoIds: List<String>): Result<Map<String, String>> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        val uid = accountStatus(token).uid
        addToPlaylistInternal(token, uid, playlistId, videoIds)
        videoIds.associateWith { it }
    }

    suspend fun removeFromPlaylist(
        playlistId: String,
        entries: List<Pair<String, String>>,
    ): Result<Unit> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        val uid = accountStatus(token).uid
        val positions = entries.mapNotNull { it.first.toIntOrNull() }.distinct().sortedDescending()
        require(positions.isNotEmpty()) { "Не удалось определить позицию песни в плейлисте." }

        // Higher indexes are removed first, so earlier indexes remain stable.
        val ranges = mutableListOf<Pair<Int, Int>>()
        var rangeStart = positions.first()
        var rangeEnd = rangeStart
        for (position in positions.drop(1)) {
            if (position == rangeStart - 1) {
                rangeStart = position
            } else {
                ranges += rangeStart to rangeEnd
                rangeStart = position
                rangeEnd = position
            }
        }
        ranges += rangeStart to rangeEnd

        val revision = playlistRevision(token, uid, playlistId)
        val diff = buildJsonArray {
            ranges.forEach { (from, to) ->
                add(
                    buildJsonObject {
                        put("op", JsonPrimitive("delete"))
                        put("from", JsonPrimitive(from))
                        put("to", JsonPrimitive(to))
                    },
                )
            }
        }
        apiForm(
            token,
            "/users/$uid/playlists/$playlistId/change",
            mapOf("revision" to revision.toString(), "diff" to diff.toString()),
        )
        Unit
    }

    private suspend fun addToPlaylistInternal(
        token: String,
        uid: String,
        playlistId: String,
        videoIds: List<String>,
    ) {
        val tracks = videoIds.map(::trackRef).distinct()
        if (tracks.isEmpty()) return
        require(tracks.all { it.second.isNotBlank() }) {
            "Для добавления песни в плейлист Яндекса не хватает ID альбома."
        }
        val revision = playlistRevision(token, uid, playlistId)
        val diff = buildJsonArray {
            add(
                buildJsonObject {
                    put("op", JsonPrimitive("insert"))
                    put("at", JsonPrimitive(0))
                    put(
                        "tracks",
                        buildJsonArray {
                            tracks.forEach { (id, albumId) ->
                                add(
                                    buildJsonObject {
                                        put("id", JsonPrimitive(id))
                                        put("albumId", JsonPrimitive(albumId))
                                    },
                                )
                            }
                        },
                    )
                },
            )
        }
        apiForm(
            token,
            "/users/$uid/playlists/$playlistId/change",
            mapOf("revision" to revision.toString(), "diff" to diff.toString()),
        )
    }

    private suspend fun playlistRevision(token: String, uid: String, playlistId: String): Int {
        val result = apiJson(token, "/users/$uid/playlists/$playlistId")
            .objectOrEmpty()["result"].objectOrEmpty()
        return result.int("revision") ?: 1
    }

    private fun trackRef(value: String): Pair<String, String> {
        val parts = value.removePrefix("yandex:").split(':')
        return (parts.getOrNull(0).orEmpty()) to (parts.getOrNull(1).orEmpty())
    }

    /** Fetches track metadata for a set of ids without relying on search ranking. */
    suspend fun tracks(ids: List<String>): Result<List<Song>> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        val clean = ids.map { raw ->
            val value = raw.removePrefix("yandex:").trim()
            if (value.contains(':')) value else trackIdFromValue(value)
        }.filter(String::isNotBlank).distinct()
        if (clean.isEmpty()) return@runCatching emptyList()
        clean.chunked(50).flatMap { batch ->
            val response = apiJson(token, "/tracks?track-ids=${encode(batch.joinToString(","))}")
            response.objectOrEmpty()["result"].arrayOrEmpty().mapNotNull(::song)
        }
    }

    /** Resolves a playable MP3 URL through Yandex's short-lived signed manifest. */
    suspend fun stream(song: Song, maxKbps: Int = Int.MAX_VALUE): Result<DesktopStream> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        require(isYandexTrackKey(song.videoId)) {
            "Для воспроизведения нужен ID трека из каталога Яндекс Музыки."
        }
        val trackId = trackId(song)

        val info = apiJson(token, "/tracks/$trackId/download-info")
            .objectOrEmpty()["result"].arrayOrEmpty()
        val mp3 = info.filter {
            it.objectOrEmpty().string("codec").equals("mp3", ignoreCase = true)
        }
        val candidates = mp3.ifEmpty { info }
        val withinCeiling = candidates.filter {
            val bitrate = it.objectOrEmpty().int("bitrateInKbps") ?: Int.MAX_VALUE
            maxKbps == Int.MAX_VALUE || bitrate <= maxKbps
        }
        val selected = if (withinCeiling.isNotEmpty()) {
            withinCeiling.maxByOrNull { it.objectOrEmpty().int("bitrateInKbps") ?: 0 }
        } else {
            // If the catalogue has no rendition below the requested ceiling, prefer its
            // smallest available copy rather than silently jumping to the highest bitrate.
            candidates.minByOrNull { it.objectOrEmpty().int("bitrateInKbps") ?: Int.MAX_VALUE }
        } ?: error("Яндекс не вернул доступный аудиоформат для этого трека.")

        val downloadInfoUrl = selected.objectOrEmpty().string("downloadInfoUrl")
            ?: error("В ответе Яндекса отсутствует ссылка на аудиоманифест.")
        val xml = rawText(downloadInfoUrl, token)
        val host = xmlTag(xml, "host") ?: error("В аудиоманифесте отсутствует host.")
        require(isYandexHost(host)) { "Яндекс вернул адрес аудиосервера вне доменов Yandex." }
        val path = xmlTag(xml, "path") ?: error("В аудиоманифесте отсутствует path.")
        val timestamp = xmlTag(xml, "ts") ?: error("В аудиоманифесте отсутствует ts.")
        val salt = xmlTag(xml, "s") ?: error("В аудиоманифесте отсутствует подпись.")
        val signature = md5(MP3_SIGN_KEY + path.removePrefix("/") + salt)
        val directUrl = "https://$host/get-mp3/$signature/$timestamp$path"
        val format = DesktopStreamFormat(
            codec = selected.objectOrEmpty().string("codec") ?: "mp3",
            kbps = selected.objectOrEmpty().int("bitrateInKbps"),
        )
        DesktopTrackLog.log("Yandex Music resolved '${song.title}' (${format.summary})")
        DesktopStream(
            url = directUrl,
            format = format,
            sourceId = "yandex",
            durationSec = song.durationText?.let(::durationSeconds),
        )
    }

    /** Returns either synced LRC or plain TEXT, with LRC preferred. */
    suspend fun lyrics(song: Song, format: String = "LRC"): Result<String> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        require(isYandexTrackKey(song.videoId)) { "Для текста песни нужен ID трека Яндекс Музыки." }
        val id = trackId(song)
        val timestamp = System.currentTimeMillis() / 1_000L
        val signature = hmacSignature("$id$timestamp")
        val response = apiJson(
            token,
            "/tracks/$id/lyrics?format=${encode(format)}&timeStamp=$timestamp&sign=${encode(signature)}",
        ).objectOrEmpty()
        val result = response["result"].objectOrEmpty()
        result.string("lyrics")?.takeIf(String::isNotBlank)
            ?: result.string("text")?.takeIf(String::isNotBlank)
            ?: result.string("downloadUrl")?.let { rawText(it, token) }?.takeIf(String::isNotBlank)
            ?: error("Для этой песни Яндекс не вернул текст.")
    }

    /** Creates a personalized My Wave session or fetches its next batch. */
    suspend fun myWave(lastTrackId: String? = null): Result<WaveBatch> = runCatching {
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки для Моей волны.")
        val existing = lastTrackId?.let(waveSessionByTrack::get)?.let(waveSessions::get)
        val context = existing ?: createWaveSession(token)
        val result = if (existing == null) {
            createWaveBatch(token, context, initial = true)
        } else {
            createWaveBatch(token, context, initial = false)
        }
        result
    }

    private suspend fun createWaveSession(token: String): WaveSessionContext {
        val body = """{"seeds":["user:onyourwave"],"includeTracksInResponse":true}"""
        val result = apiJson(token, "/rotor/session/new", body).objectOrEmpty()["result"].objectOrEmpty()
        val sessionId = result.string("radioSessionId")?.takeIf(String::isNotBlank)
            ?: error("Яндекс не вернул ID сессии Моей волны.")
        val context = WaveSessionContext(
            id = sessionId,
            batchId = result.string("batchId"),
            initialSequence = result["sequence"].arrayOrEmpty(),
        )
        waveSessions[sessionId] = context
        return context
    }

    private suspend fun createWaveBatch(
        token: String,
        context: WaveSessionContext,
        initial: Boolean,
    ): WaveBatch {
        val entries: List<JsonElement>
        val batchId: String?
        if (initial) {
            entries = context.initialSequence
            context.initialSequence = emptyList()
            batchId = context.batchId
        } else {
            val queue = context.playedTrackIds.joinToString(",") { "\"${jsonEscape(it)}\"" }
            val body = """{"queue":[$queue]}"""
            val response = apiJson(token, "/rotor/session/${encode(context.id)}/tracks", body)
                .objectOrEmpty()["result"].objectOrEmpty()
            entries = response["sequence"].arrayOrEmpty()
            batchId = response.string("batchId") ?: context.batchId
            context.batchId = batchId
        }
        val songs = entries.mapNotNull { item ->
            val track = item.objectOrEmpty()["track"] ?: item
            song(track)?.copy(radioName = "Моя волна")?.also { resolved ->
                waveSessionByTrack[resolved.videoId] = context.id
                waveBatchByTrack[resolved.videoId] = batchId.orEmpty()
            }
        }
        if (songs.isEmpty()) error("Яндекс не вернул треки для Моей волны.")
        WaveBatch(songs, batchId, context.id)
    }

    /** Sends radio-session feedback so recommendations learn from listening behaviour. */
    suspend fun waveFeedback(
        type: String,
        song: Song? = null,
        batchId: String? = song?.videoId?.let(waveBatchByTrack::get),
        totalPlayedSeconds: Int? = null,
        from: String? = null,
    ): Result<Unit> = runCatching {
        require(type in setOf("radioStarted", "trackStarted", "trackFinished", "skip")) {
            "Неизвестный тип события радиостанции."
        }
        val token = tokenOrNull() ?: error("Подключи аккаунт Яндекс Музыки.")
        if (type != "radioStarted" && song == null) error("Для события $type нужен трек.")
        val sessionId = song?.videoId?.let(waveSessionByTrack::get)
            ?: error("Не найдена активная сессия Моей волны для этого трека.")
        val context = waveSessions[sessionId] ?: error("Сессия Моей волны уже завершена.")
        val effectiveBatch = batchId?.takeIf(String::isNotBlank)
            ?: song?.videoId?.let(waveBatchByTrack::get)?.takeIf(String::isNotBlank)
            ?: context.batchId
        if (type == "trackStarted" && waveStartedSessions.add(sessionId)) {
            runCatching { postWaveFeedback(token, sessionId, "radioStarted", null, effectiveBatch, null, from ?: "desktop-lumen") }
                .onFailure { waveStartedSessions.remove(sessionId) }
        }
        if (type == "trackFinished" || type == "skip") {
            song?.let { completed ->
                val trackRef = feedbackTrackId(completed)
                if (trackRef !in context.playedTrackIds) context.playedTrackIds.add(trackRef)
            }
        }
        postWaveFeedback(token, sessionId, type, song, effectiveBatch, totalPlayedSeconds, from)
        if (type == "radioStarted") waveStartedSessions.add(sessionId)
        Unit
    }

    private suspend fun postWaveFeedback(
        token: String,
        sessionId: String,
        type: String,
        song: Song?,
        batchId: String?,
        totalPlayedSeconds: Int?,
        from: String?,
    ) {
        val event = buildJsonObject {
            put("type", JsonPrimitive(type))
            put("timestamp", JsonPrimitive(Instant.now().toString()))
            song?.let { put("trackId", JsonPrimitive(feedbackTrackId(it))) }
            totalPlayedSeconds?.takeIf { it > 0 }?.let {
                put("totalPlayedSeconds", JsonPrimitive(it))
            }
        }
        val body = buildJsonObject {
            put("event", event)
            batchId?.takeIf(String::isNotBlank)?.let { put("batchId", JsonPrimitive(it)) }
            from?.takeIf(String::isNotBlank)?.let { put("from", JsonPrimitive(it)) }
        }
        apiText(token, "/rotor/session/${encode(sessionId)}/feedback", body.toString())
    }

    /** Feedback IDs retain the album suffix when Yandex supplied one. */
    private fun feedbackTrackId(song: Song): String {
        val (id, albumId) = trackRef(song.videoId)
        return if (albumId.isBlank()) id else "$id:$albumId"
    }

    private suspend fun accountStatus(token: String): Account {
        val result = apiJson(token, "/account/status").objectOrEmpty()["result"].objectOrEmpty()
        val account = result["account"].objectOrEmpty()
        val uid = account.string("uid") ?: error("Яндекс не вернул ID аккаунта.")
        return Account(
            uid = uid,
            login = account.string("login").orEmpty(),
            displayName = account.string("displayName")
                ?: account.string("fullName")
                ?: account.string("login")
                ?: "Яндекс Музыка",
        )
    }

    private fun storeToken(token: String) {
        when {
            DesktopPlatform.isWindows -> {
                val protected = DesktopWindowsCrypto.protect(token.toByteArray(StandardCharsets.UTF_8))
                    ?: error("Не удалось защитить токен через Windows DPAPI.")
                persistence.saveString(TOKEN_KEY, Base64.getEncoder().encodeToString(protected))
            }
            DesktopPlatform.isLinux -> {
                val saved = DesktopSecretStore.store(
                    label = SECRET_LABEL,
                    attributes = secretAttributes(),
                    secret = token.toByteArray(StandardCharsets.UTF_8),
                )
                check(saved) { "Хранилище паролей Linux недоступно. Токен не сохранён." }
            }
            else -> error("Защищённое хранилище токенов пока поддерживается на Windows и Linux.")
        }
    }

    private fun tokenOrNull(): String? {
        return when {
            DesktopPlatform.isWindows -> {
                val encoded = persistence.string(TOKEN_KEY)
                if (encoded.isBlank()) {
                    null
                } else {
                    runCatching {
                        val protected = Base64.getDecoder().decode(encoded)
                        DesktopWindowsCrypto.unprotect(protected)?.toString(StandardCharsets.UTF_8)
                    }.getOrNull()?.takeIf(String::isNotBlank)
                }
            }
            DesktopPlatform.isLinux -> DesktopSecretStore.lookup(secretAttributes())
                ?.toString(StandardCharsets.UTF_8)?.takeIf(String::isNotBlank)
            else -> null
        }
    }

    private fun secretAttributes() = mapOf(
        "application" to "lumen",
        "account" to SECRET_ACCOUNT,
    )

    private suspend fun apiJson(token: String, path: String, body: String? = null): JsonElement {
        val text = apiText(token, path, body)
        return json.parseToJsonElement(text)
    }

    private suspend fun apiText(token: String, path: String, body: String? = null): String =
        withContext(Dispatchers.IO) {
            val uri = URI.create(BASE_URL + path)
            val builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(25))
                .header("Authorization", "OAuth $token")
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
            if (body == null) {
                builder.GET()
            } else {
                builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            }
            val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (response.statusCode() !in 200..299) {
                val suffix = if (response.statusCode() == 401 || response.statusCode() == 403) {
                    " Проверь OAuth-токен и подписку."
                } else {
                    ""
                }
                error("Яндекс Музыка вернула HTTP ${response.statusCode()}.$suffix")
            }
            response.body()
        }

    private suspend fun apiForm(token: String, path: String, fields: Map<String, String>): String =
        withContext(Dispatchers.IO) {
            val body = fields.entries.joinToString("&") { (key, value) ->
                "${encode(key)}=${encode(value)}"
            }
            val request = HttpRequest.newBuilder(URI.create(BASE_URL + path))
                .timeout(Duration.ofSeconds(25))
                .header("Authorization", "OAuth $token")
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("User-Agent", USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (response.statusCode() !in 200..299) {
                error("Яндекс Музыка вернула HTTP ${response.statusCode()} при обновлении медиатеки.")
            }
            response.body()
        }

    private suspend fun rawText(url: String, token: String): String = withContext(Dispatchers.IO) {
        val uri = URI.create(url)
        val host = uri.host?.lowercase() ?: error("Яндекс вернул ссылку без имени хоста.")
        require(uri.scheme.equals("https", ignoreCase = true) && isYandexHost(host)) {
            "Яндекс вернул небезопасную или постороннюю ссылку."
        }
        val builder = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(25))
            .header("User-Agent", USER_AGENT)
            .header("Authorization", "OAuth $token")
        val response = http.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() !in 200..299) error("Не удалось получить данные Яндекса: HTTP ${response.statusCode()}.")
        response.body()
    }

    private fun isYandexHost(raw: String): Boolean {
        val host = raw.lowercase().trimEnd('.')
        return host == "yandex.net" || host.endsWith(".yandex.net") ||
            host == "yandex.ru" || host.endsWith(".yandex.ru")
    }

    private fun trackResults(element: JsonElement?): List<Song> =
        element.objectOrEmpty()["results"].arrayOrEmpty().mapNotNull(::song)

    private fun browseResults(
        element: JsonElement?,
        type: BrowseType,
        prefix: String,
    ): List<SearchResult> = element.objectOrEmpty()["results"].arrayOrEmpty().mapNotNull { item ->
        val value = item.objectOrEmpty()
        val id = value.string("id") ?: value.string("kind") ?: return@mapNotNull null
        val title = value.string("title")
            ?: value.string("name")
            ?: return@mapNotNull null
        val subtitle = when (type) {
            BrowseType.ALBUM -> value["artists"].arrayOrEmpty().mapNotNull { it.objectOrEmpty().string("name") }.joinToString(", ")
            BrowseType.ARTIST -> "Исполнитель"
            BrowseType.PLAYLIST -> value.int("trackCount")?.let { "$it треков" }.orEmpty()
            BrowseType.OTHER -> ""
        }
        SearchResult.Browse(
            BrowseItem(
                browseId = "yandex:$prefix:$id",
                title = title,
                subtitle = subtitle,
                thumbnailUrl = cover(value),
                type = type,
            ),
        )
    }

    private fun song(element: JsonElement): Song? {
        val value = element.objectOrEmpty()
        val id = value.string("id") ?: value.string("realId") ?: return null
        val artists = value["artists"].arrayOrEmpty().mapNotNull { artist ->
            val data = artist.objectOrEmpty()
            val name = data.string("name") ?: return@mapNotNull null
            ArtistRef(name = name, browseId = data.string("id"))
        }
        val albums = value["albums"].arrayOrEmpty()
        val album = albums.firstOrNull()?.objectOrEmpty() ?: JsonObject(emptyMap())
        val durationMs = value.int("durationMs")?.toLong()
        val durationText = durationMs?.takeIf { it > 0 }?.let {
            val seconds = it / 1_000L
            "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
        }
        return Song(
            videoId = "yandex:$id:${album.string("id").orEmpty()}",
            title = value.string("title")?.takeIf(String::isNotBlank) ?: "Без названия",
            artist = artists.joinToString(", ") { it.name }.ifBlank { "Неизвестный исполнитель" },
            thumbnailUrl = cover(value) ?: cover(album),
            durationText = durationText,
            artistId = artists.firstOrNull()?.browseId,
            artists = artists,
            albumId = album.string("id"),
            albumName = album.string("title"),
            isVideo = false,
            isVideoOrigin = false,
            isExplicit = value["contentWarning"]?.jsonPrimitive?.contentOrNull
                ?.contains("explicit", ignoreCase = true),
        )
    }

    private fun cover(value: JsonObject): String? {
        val raw = value.string("coverUri")
            ?: value.string("ogImage")
            ?: value["cover"].objectOrEmpty().string("uri")
            ?: return null
        val sized = raw.replace("%%", "600x600")
        return if (sized.startsWith("http://") || sized.startsWith("https://")) sized else "https://$sized"
    }

    private fun trackId(song: Song): String = trackIdFromValue(song.videoId)

    private fun trackIdFromValue(value: String): String {
        if (value.startsWith("yandex:")) return value.removePrefix("yandex:").substringBefore(':')
        return value.substringBefore(':')
    }

    private fun durationSeconds(value: String): Int? {
        val parts = value.split(':').mapNotNull(String::toIntOrNull)
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3_600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun xmlTag(xml: String, name: String): String? =
        Regex("<$name>(.*?)</$name>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(xml)?.groupValues?.getOrNull(1)?.trim()

    private fun md5(value: String): String =
        MessageDigest.getInstance("MD5").digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun hmacSignature(message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(LYRICS_SIGN_KEY.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(message.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

    private fun jsonEscape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun JsonElement?.objectOrEmpty(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())

    private fun JsonElement?.arrayOrEmpty(): List<JsonElement> =
        (this as? JsonArray)?.toList().orEmpty()

    private fun JsonObject.getValueOrNull(key: String): JsonElement? = this[key]

    private fun JsonObject.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        this[key]?.jsonPrimitive?.intOrNull
}
