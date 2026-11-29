package com.music.rambox.data.sources

/**
 * The kinds of source this build knows how to talk to.
 *
 * Fixed and small on purpose. [rank] is the order sources are tried — addons
 * and custom module indexes first, then the built-in Yandex Music catalogue,
 * then optional JioSaavn. YouTube remains only as a legacy adapter for old
 * queue entries and is no longer seeded as a catalogue source.
 */
enum class SourceKind(
    val label: String,
    val detail: String,
    val labels: List<String>,
    val needsServer: Boolean,
    val canServeLossless: Boolean,
    val worthPrefetching: Boolean = false,
    val rank: Int,
) {
    ADDON(
        label = "Addon",
        detail = "An addon server you host or were given a link to. Searched and streamed over plain HTTP.",
        labels = listOf("FLAC", "Lossless", "Hi-Res"),
        needsServer = true,
        canServeLossless = true,
        rank = 0,
    ),
    CUSTOM_MODULE(
        label = "Custom module",
        detail = "Your own compatible module index. Tried before built-in catalogues.",
        labels = listOf("FLAC", "Lossless", "Hi-Res", "Plugins"),
        needsServer = true,
        canServeLossless = true,
        rank = 0,
    ),
    MODULE(
        label = "Module source",
        detail = "A legacy module index kept for stored configurations.",
        labels = listOf("FLAC", "Lossless", "Hi-Res", "Plugins"),
        needsServer = true,
        canServeLossless = true,
        rank = 1,
    ),
    YANDEX(
        label = "Яндекс Музыка",
        detail = "Основной каталог LUMEN. Требуется OAuth-токен аккаунта Яндекс Музыки.",
        labels = listOf("Полный каталог", "Стриминг", "OAuth"),
        // The editor asks for an OAuth token rather than a server URL.
        needsServer = true,
        canServeLossless = false,
        worthPrefetching = true,
        rank = 2,
    ),
    JIOSAAVN(
        label = "JioSaavn",
        detail = "Optional JioSaavn streams up to 320kbps AAC/MP4. Catalogue matching can select the wrong song.",
        labels = listOf("High Quality", "320kbps"),
        needsServer = false,
        canServeLossless = false,
        worthPrefetching = true,
        rank = 3,
    ),
    /**
     * Legacy only. New installs no longer seed YouTube and old saved source
     * entries are migrated out; the adapter remains so older code paths and
     * historic queue items can be handled without a hard class removal.
     */
    YOUTUBE(
        label = "YouTube Music",
        detail = "Legacy YouTube Music source.",
        labels = listOf("Legacy"),
        needsServer = false,
        canServeLossless = false,
        rank = 4,
    );

    val isUserAdded: Boolean get() = rank == USER_ADDED

    companion object {
        const val USER_ADDED = 0
    }
}
