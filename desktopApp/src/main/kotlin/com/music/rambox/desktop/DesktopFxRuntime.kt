package com.music.rambox.desktop

import javafx.application.Platform
import java.util.concurrent.CountDownLatch

/** Starts JavaFX only for the optional Spotify sign-in window. */
internal object DesktopFxRuntime {
    val available: Boolean by lazy { start() }

    private fun start(): Boolean = runCatching {
        val started = CountDownLatch(1)
        try {
            Platform.startup { started.countDown() }
        } catch (_: IllegalStateException) {
            // Another JavaFX surface already started the toolkit.
            started.countDown()
        }
        Platform.setImplicitExit(false)
        started.await()
        true
    }.onFailure {
        DesktopTrackLog.log("JavaFX unavailable; Spotify sign-in is disabled: ${it.message}")
    }.getOrDefault(false)
}
