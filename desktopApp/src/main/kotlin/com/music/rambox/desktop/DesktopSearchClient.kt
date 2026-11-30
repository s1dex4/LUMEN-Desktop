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
import com.music.rambox.data.model.Song
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * LUMEN Desktop's catalogue gateway. Every remote catalogue operation now goes
 * through the Yandex Music adapter; the player and screens keep their shared
 * queue/page models so that the desktop presentation does not need a rewrite.
 */
object DesktopSearchClient {
    suspend fun search(query: String, filter: SearchFilter = SearchFilter.SONGS): Result<List<SearchResult>> =
        YandexMusicApi.search(query, filter)

    suspend fun home(): Result<HomeFeed> = YandexMusicApi.home()
    suspend fun homeRecentlyPlayed(): Result<HomeShelf?> = YandexMusicApi.homeRecentlyPlayed()
    suspend fun moreHome(token: String): Result<HomeFeed> = YandexMusicApi.moreHome(token)
    suspend fun homeSupplement(browseId: String): Result<List<HomeShelf>> = YandexMusicApi.homeSupplement(browseId)
    val HOME_SUPPLEMENT_BROWSE_IDS: List<String> get() = YandexMusicApi.HOME_SUPPLEMENT_BROWSE_IDS
    suspend fun moodAndGenres(): Result<List<MoodGenreSection>> = YandexMusicApi.moodAndGenres()
    suspend fun moodGenreShelves(browseId: String, params: String?): Result<List<HomeShelf>> =
        YandexMusicApi.moodGenreShelves(browseId, params)
    suspend fun moodGenreArtwork(browseId: String, params: String?): Result<String?> =
        YandexMusicApi.moodGenreArtwork(browseId, params)

    suspend fun browse(browseId: String, fallback: BrowseItem? = null): Result<DesktopCollection> =
        YandexMusicApi.browse(browseId, fallback)

    suspend fun moreCollectionSongs(
        token: String,
        artistFallback: String? = null,
    ): Result<Pair<List<Song>, String?>> = YandexMusicApi.moreCollectionSongs(token, artistFallback)

    suspend fun history(): Result<List<Song>> = YandexMusicApi.history()
    suspend fun radio(videoId: String): Result<List<Song>> = YandexMusicApi.radio(videoId)
    internal suspend fun waveStations(): Result<List<DesktopWaveStation>> = YandexMusicApi.waveStations()
    suspend fun stationRadio(stationId: String, queueTrackId: String? = null): Result<List<Song>> =
        YandexMusicApi.stationRadio(stationId, queueTrackId)
    internal suspend fun startRadioSession(seed: String, diversity: String, language: String): Result<DesktopWaveBatch> =
        YandexMusicApi.startRadioSession(seed, diversity, language)
    internal suspend fun nextRadioSessionBatch(): Result<DesktopWaveBatch> = YandexMusicApi.nextRadioSessionBatch()
    suspend fun trackLinks(videoId: String): Result<Song> = YandexMusicApi.trackLinks(videoId)
    suspend fun library(): Result<LibraryPage> = YandexMusicApi.library()
    suspend fun syncLikedIds(firstToken: String, onIds: suspend (Set<String>) -> Unit) =
        YandexMusicApi.syncLikedIds(firstToken, onIds)

    suspend fun rate(videoId: String, status: LikeStatus): Result<Unit> = YandexMusicApi.rate(videoId, status)
    suspend fun artistPage(browseId: String): Result<ArtistPage> = YandexMusicApi.artistPage(browseId)
    suspend fun findArtistPageId(name: String): Result<String?> = YandexMusicApi.findArtistPageId(name)
    suspend fun setSubscribed(channelId: String, subscribed: Boolean): Result<Unit> =
        YandexMusicApi.setSubscribed(channelId, subscribed)

    suspend fun createPlaylist(
        title: String,
        privacy: PlaylistPrivacy,
        videoIds: List<String> = emptyList(),
    ): Result<String> = YandexMusicApi.createPlaylist(title, privacy, videoIds)

    suspend fun deletePlaylist(playlistId: String): Result<Unit> = YandexMusicApi.deletePlaylist(playlistId)
    suspend fun renamePlaylist(playlistId: String, title: String): Result<Unit> =
        YandexMusicApi.renamePlaylist(playlistId, title)

    suspend fun addToPlaylist(playlistId: String, videoIds: List<String>): Result<Map<String, String>> =
        YandexMusicApi.addToPlaylist(playlistId, videoIds)

    suspend fun removeFromPlaylist(playlistId: String, entries: List<Pair<String, String>>): Result<Unit> =
        YandexMusicApi.removeFromPlaylist(playlistId, entries)

    suspend fun searchTypeahead(input: String): Result<List<SearchResult>> = YandexMusicApi.searchTypeahead(input)
    suspend fun searchSuggestions(input: String): Result<List<String>> = YandexMusicApi.searchSuggestions(input)

    // Account sessions in LUMEN are one Yandex OAuth token, not Google profiles or channel cookies.
    suspend fun accountMenu(): Result<JsonObject> =
        Result.failure(UnsupportedOperationException("Google account menus are not used by LUMEN."))

    suspend fun accountsList(): Result<JsonObject> =
        Result.failure(UnsupportedOperationException("Google channel switching is not used by LUMEN."))

    internal fun userPlaylists(items: List<com.music.rambox.data.model.ShelfItem>) =
        YandexMusicApi.userPlaylists(items)

    internal fun isVideoId(id: String): Boolean = YandexMusicApi.isTrackId(id)

    /** Every object named [name] anywhere under [root], depth first. */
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
    val continuation: String? = null,
    val owned: Boolean? = null,
    val loading: Boolean = false,
) {
    /** The playlist kind in Yandex's uid:kind identity, or the legacy id. */
    val playlistId: String
        get() = if (browseId.startsWith("ym:playlist:")) browseId.substringAfterLast(':')
        else browseId.removePrefix("VL")
}

internal fun browseTypeOf(browseId: String): BrowseType = when {
    browseId.startsWith("ym:album:") || browseId.startsWith("MPREb_") || browseId.startsWith("OLAK5uy_") -> BrowseType.ALBUM
    browseId.startsWith("ym:playlist:") || browseId.startsWith("VL") -> BrowseType.PLAYLIST
    browseId.startsWith("ym:artist:") || browseId.startsWith("UC") -> BrowseType.ARTIST
    else -> BrowseType.OTHER
}
