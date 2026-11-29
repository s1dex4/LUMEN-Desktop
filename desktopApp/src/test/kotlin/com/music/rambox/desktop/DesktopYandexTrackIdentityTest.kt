package com.music.rambox.desktop

import com.music.rambox.data.model.Song
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopYandexTrackIdentityTest {

    @Test
    fun acceptsYandexTrackIdsWithOrWithoutAlbumSuffix() {
        assertTrue(isYandexTrackKey("yandex:123456"))
        assertTrue(isYandexTrackKey("yandex:123456:98765"))
    }

    @Test
    fun rejectsLegacyYoutubeAndLocalIds() {
        assertFalse(isYandexTrackKey("dQw4w9WgXcQ"))
        assertFalse(isYandexTrackKey("local:track-123"))
        assertFalse(isYandexTrackKey("jiosaavn:123456"))
    }

    @Test
    fun originalIdentityRequiresAYandexCatalogKey() {
        fun song(id: String) = Song(
            videoId = id,
            title = "Example track",
            artist = "Example artist",
            thumbnailUrl = null,
        )

        assertTrue(DesktopSourceRegistry.hasYandexOriginal(song("yandex:123456:98765")))
        assertFalse(DesktopSourceRegistry.hasYandexOriginal(song("dQw4w9WgXcQ")))
        assertFalse(DesktopSourceRegistry.hasYandexOriginal(song("local:track-123")))
    }
}
