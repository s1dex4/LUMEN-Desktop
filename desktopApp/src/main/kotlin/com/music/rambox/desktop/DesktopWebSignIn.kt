package com.music.rambox.desktop

import java.net.CookieHandler
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javafx.application.Platform
import javafx.concurrent.Worker
import javafx.geometry.Insets
import javafx.scene.Scene
import javafx.scene.control.Label
import javafx.scene.layout.BorderPane
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.layout.Region
import javafx.scene.web.WebView
import javafx.stage.Stage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Optional Spotify sign-in through a temporary JavaFX WebView.
 *
 * Only the short-lived sp_dc session cookie is returned to the Spotify integration.
 * The WebView's profile is deleted when the sign-in window closes.
 */
internal object DesktopWebSignIn {
    private const val SPOTIFY_COOKIE = "sp_dc"
    private const val SPOTIFY_URL = "https://open.spotify.com/"
    private const val SPOTIFY_ORIGIN = "https://open.spotify.com"

    val available: Boolean get() = DesktopFxRuntime.available

    suspend fun captureSpotify(): String {
        check(available) { "Окно входа Spotify недоступно: JavaFX не запустился." }
        DesktopWebCookies.install()
        return suspendCancellableCoroutine { continuation ->
            Platform.runLater {
                val window = SignInWindow { result ->
                    if (continuation.isActive) continuation.resumeWith(result)
                }
                continuation.invokeOnCancellation { Platform.runLater(window::cancel) }
                window.show()
            }
        }
    }

    private fun spotifySession(): String? = runCatching {
        CookieHandler.getDefault()
            .get(URI(SPOTIFY_URL), emptyMap())["Cookie"]
            .orEmpty()
            .joinToString("; ")
            .split(';')
            .map(String::trim)
            .firstOrNull { it.substringBefore('=') == SPOTIFY_COOKIE }
            ?.substringAfter('=')
            ?.takeIf(String::isNotBlank)
    }.getOrNull()

    private class SignInWindow(
        private val finish: (Result<String>) -> Unit,
    ) {
        private val stage = Stage()
        private val root = BorderPane()
        private val where = Label().apply { style = "-fx-text-fill: #aaaaaa;" }
        private var view: WebView? = null
        private var storage: Path? = null
        private var done = false

        init {
            stage.title = "Sign in to Spotify"
            val startOver = javafx.scene.control.Button("Start over").apply { setOnAction { load() } }
            val bar = HBox(8.0, startOver, Region().also { HBox.setHgrow(it, Priority.ALWAYS) }, where)
            bar.padding = Insets(8.0)
            root.bottom = bar
            stage.scene = Scene(root, 480.0, 760.0)
            stage.setOnHidden { cancel() }
            load()
        }

        fun show() = stage.show()

        fun cancel() = complete(Result.failure(CancellationException("Spotify sign-in window closed")))

        private fun load() {
            discard()
            DesktopWebCookies.reset()
            val folder = Files.createTempDirectory("lumen-spotify-sign-in-").also { storage = it }
            val next = WebView().also { view = it }
            val engine = next.engine
            engine.userDataDirectory = folder.toFile()
            engine.locationProperty().addListener { _, _, url -> where.text = hostOf(url) }
            engine.loadWorker.stateProperty().addListener { _, _, state ->
                if (state == Worker.State.SUCCEEDED && view === next) onPage(engine.location.orEmpty())
            }
            root.center = next
            engine.load("https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F")
        }

        private fun onPage(url: String) {
            if (url.startsWith(SPOTIFY_ORIGIN)) {
                spotifySession()?.let { complete(Result.success(it)) }
            }
        }

        private fun complete(result: Result<String>) {
            if (done) return
            done = true
            if (result.isSuccess) DesktopTrackLog.log("sign-in: Spotify session captured in LUMEN")
            stage.close()
            discard()
            DesktopWebCookies.reset()
            finish(result)
        }

        private fun hostOf(url: String): String = runCatching { URI(url).host }.getOrNull().orEmpty()

        private fun discard() {
            view?.engine?.load("about:blank")
            view = null
            storage?.toFile()?.let { folder ->
                if (!folder.deleteRecursively()) {
                    DesktopTrackLog.log("Spotify sign-in: could not delete ${folder.name} yet; removing it at exit")
                    Runtime.getRuntime().addShutdownHook(Thread { folder.deleteRecursively() })
                }
            }
            storage = null
        }
    }
}

/** A resettable cookie handler shared by JavaFX WebViews in this process. */
internal object DesktopWebCookies : CookieHandler() {
    @Volatile
    private var jar: CookieHandler = com.sun.webkit.network.CookieManager()

    fun install() = setDefault(this)

    fun reset() {
        jar = com.sun.webkit.network.CookieManager()
    }

    override fun get(uri: URI, requestHeaders: Map<String, List<String>>): Map<String, List<String>> =
        jar.get(uri, requestHeaders)

    override fun put(uri: URI, responseHeaders: Map<String, List<String>>) = jar.put(uri, responseHeaders)
}
