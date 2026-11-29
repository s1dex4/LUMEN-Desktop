package com.music.rambox.desktop

import com.music.rambox.data.model.ArtistPage
import com.music.rambox.data.model.BrowseItem
import com.music.rambox.data.model.BrowseType
import com.music.rambox.data.model.HomeFeed
import com.music.rambox.data.model.HomeShelf
import com.music.rambox.data.model.LibraryPage
import com.music.rambox.data.model.LikeStatus
import com.music.rambox.data.model.MoodGenreSection
import com.music.rambox.data.model.PlaylistPrivacy
import com.music.rambox.data.model.SearchFilter
import com.music.rambox.data.model.SearchResult
import com.music.rambox.data.model.ShelfItem
import com.music.rambox.data.model.Song
import com.music.rambox.data.model.UserPlaylist
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * LUMEN's desktop catalogue gateway.
 *
 * Search, browsing, playback, account data and playlist changes all go through
 * YandexMusicClient. The UI keeps its existing stable page models; provider-
 * specific identifiers are carried in yandex:<track>:<album> and
 * yandex:<kind>:<id> strings.
 */
object DesktopSearchClient {

    suspend fun search(
        query: String,
        filter: SearchFilter = SearchFilter.SONGS,
    ): Result<List<SearchResult>> {
        if (query.isBlank()) return Result.success(emptyList())
        return YandexMusicClient.search(query.trim(), filter)
    }

    suspend fun home(): Result<HomeFeed> = YandexMusicClient.home()

    suspend fun moreHome(token: String): Result<HomeFeed> = YandexMusicClient.moreHome(token)

    suspend fun homeSupplement(@Suppress("UNUSED_PARAMETER") browseId: String): Result<List<HomeShelf>> =
        Result.success(emptyList())

    val HOME_SUPPLEMENT_BROWSE_IDS: List<String> get() = emptyList()

    suspend fun moodAndGenres(): Result<List<MoodGenreSection>> = Result.success(emptyList())

    suspend fun moodGenreShelves(
        @Suppress("UNUSED_PARAMETER") browseId: String,
        @Suppress("UNUSED_PARAMETER") params: String?,
    ): Result<List<HomeShelf>> = Result.success(emptyList())

    suspend fun moodGenreArtwork(
        @Suppress("UNUSED_PARAMETER") browseId: String,
        @Suppress("UNUSED_PARAMETER") params: String?,
    ): Result<String?> = Result.success(null)

    /** Opens a Yandex album, playlist, artist page or My Wave station. */
    suspend fun browse(browseId: String, fallback: BrowseItem? = null): Result<DesktopCollection> =
        YandexMusicClient.browse(browseId, fallback)

    /** My Wave uses the last played track as its continuation cursor. */
    suspend fun moreCollectionSongs(
        token: String,
        @Suppress("UNUSED_PARAMETER") artistFallback: String? = null,
    ): Result<Pair<List<Song>, String?>> =
        if (token.startsWith("yandex:") || token.contains(':')) {
            YandexMusicClient.moreHome(token).map { feed ->
                val songs = feed.shelves.flatMap { shelf ->
                    shelf.items.mapNotNull { item ->
                        item.videoId?.let { id ->
                            Song(
                                videoId = id,
                                title = item.title,
                                artist = item.subtitle,
                                thumbnailUrl = item.thumbnailUrl,
                            )
                        }
                    }
                }
                songs to feed.continuation
            }
        } else {
            Result.success(emptyList<Song>() to null)
        }

    /** Local play history is kept even when the account is signed out. */
    suspend fun history(): Result<List<Song>> = runCatching { DesktopPersistence().history() }

    suspend fun radio(@Suppress("UNUSED_PARAMETER") videoId: String): Result<List<Song>> =
        YandexMusicClient.myWave().map { it.songs }

    suspend fun trackLinks(videoId: String): Result<Song> =
        YandexMusicClient.tracks(listOf(videoId)).map { tracks ->
            tracks.firstOrNull() ?: error("Яндекс не вернул сведения о треке.")
        }

    suspend fun library(): Result<LibraryPage> = YandexMusicClient.library()

    /** Pass the current full liked set through the desktop's existing sync callback. */
    suspend fun syncLikedIds(
        @Suppress("UNUSED_PARAMETER") firstToken: String,
        onIds: suspend (Set<String>) -> Unit,
    ) {
        val liked = YandexMusicClient.library().getOrNull()?.likedSongs ?: return
        onIds(liked.mapTo(HashSet()) { it.videoId })
    }

    suspend fun rate(videoId: String, status: LikeStatus): Result<Unit> =
        YandexMusicClient.rate(videoId, status)

    suspend fun artistPage(browseId: String): Result<ArtistPage> =
        YandexMusicClient.artistPage(browseId)

    suspend fun setSubscribed(
        @Suppress("UNUSED_PARAMETER") channelId: String,
        @Suppress("UNUSED_PARAMETER") subscribed: Boolean,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Подписки на исполнителей пока не поддерживаются API-клиентом LUMEN."))

    suspend fun createPlaylist(
        title: String,
        privacy: PlaylistPrivacy,
        videoIds: List<String> = emptyList(),
    ): Result<String> = YandexMusicClient.createPlaylist(title, privacy, videoIds)

    suspend fun deletePlaylist(playlistId: String): Result<Unit> =
        YandexMusicClient.deletePlaylist(playlistId)

    suspend fun renamePlaylist(playlistId: String, title: String): Result<Unit> =
        YandexMusicClient.renamePlaylist(playlistId, title)

    suspend fun addToPlaylist(playlistId: String, videoIds: List<String>): Result<Map<String, String>> =
        YandexMusicClient.addToPlaylist(playlistId, videoIds)

    suspend fun removeFromPlaylist(
        playlistId: String,
        entries: List<Pair<String, String>>,
    ): Result<Unit> = YandexMusicClient.removeFromPlaylist(playlistId, entries)

    suspend fun searchTypeahead(input: String): Result<List<SearchResult>> =
        search(input, SearchFilter.ALL)

    suspend fun searchSuggestions(input: String): Result<List<String>> =
        search(input, SearchFilter.ALL).map { rows ->
            rows.mapNotNull { row ->
                when (row) {
                    is SearchResult.TopTrack -> row.song.title
                    is SearchResult.Track -> row.song.title
                    is SearchResult.Browse -> row.item.title
                }
            }.distinct().take(8)
        }

    suspend fun accountMenu(): Result<JsonObject> =
        Result.failure(UnsupportedOperationException("Google account menus are not used in LUMEN."))

    suspend fun accountsList(): Result<JsonObject> =
        Result.failure(UnsupportedOperationException("Google account profiles are not used in LUMEN."))

    /** Account playlists in the shape expected by the existing playlist picker. */
    internal fun userPlaylists(items: List<ShelfItem>): List<UserPlaylist> =
        items.mapNotNull { item ->
            val id = item.browseId
                ?.takeIf { it.startsWith("yandex:playlist:") }
                ?.removePrefix("yandex:playlist:")
                ?: return@mapNotNull null
            UserPlaylist(
                playlistId = id,
                title = item.title,
                subtitle = item.subtitle,
                thumbnailUrl = item.thumbnailUrl,
            )
        }

    /** True for the Yandex-prefixed track identifiers used by the desktop queue. */
    internal fun isVideoId(id: String): Boolean =
        id.startsWith("yandex:") && id.removePrefix("yandex:").substringBefore(':').isNotBlank()

    /** Retained as a JSON utility for settings and diagnostics that inspect API payloads. */
    internal fun renderers(root: JsonElement, name: String): List<JsonObject> = buildList {
        fun walk(element: JsonElement) {
            when (element) {
                is JsonObject -> element.forEach { (key, value) ->
                    if (key == name && value is JsonObject) add(value)
                    walk(value)
                }
                is JsonArray -> element.forEach(::walk)
                else -> Unit
            }
        }
        walk(root)
    }
}

data class DesktopCollection(
    val browseId: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String?,
    val type: BrowseType,
    val songs: List<Song>,
    /** The token for the rows after these, or null once there are none. */
    val continuation: String? = null,
    /** Whether this is a playlist the account made rather than one it saved. */
    val owned: Boolean? = null,
    /** A page opened before its tracks have arrived. */
    val loading: Boolean = false,
) {
    /** The Yandex playlist kind is carried after yandex:playlist:. */
    val playlistId: String get() =
        if (browseId.startsWith("yandex:playlist:")) browseId.removePrefix("yandex:playlist:")
        else browseId.removePrefix("VL")
}

internal fun browseTypeOf(browseId: String): BrowseType = when {
    browseId.startsWith("yandex:album:") || browseId.startsWith("MPREb_") -> BrowseType.ALBUM
    browseId.startsWith("yandex:playlist:") || browseId.startsWith("VL") || browseId == "yandex:wave" -> BrowseType.PLAYLIST
    browseId.startsWith("yandex:artist:") || browseId.startsWith("UC") -> BrowseType.ARTIST
    else -> BrowseType.OTHER
}
