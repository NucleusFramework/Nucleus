package dev.nucleusframework.webview.web.windows

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.nucleusframework.core.runtime.NucleusApp
import dev.nucleusframework.webview.web.NativeWebView
import dev.nucleusframework.webview.web.WebViewError
import dev.nucleusframework.window.tao.NucleusPlatformView
import kotlinx.coroutines.CompletableDeferred
import java.io.File

/**
 * Windows [NativeWebView] backed by WebView2 (`CoreWebView2CompositionController` +
 * DirectComposition), embedded through Nucleus `NativeView`.
 *
 * The platform handle is not a child HWND: WebView2 draws into a DComp visual the native side
 * owns, so [NucleusPlatformView.HWnd.hwndHandle] is `0L` and placement goes through
 * [NucleusPlatformView.setBounds] / [NucleusPlatformView.setCornerRadius].
 *
 * Must be created on the parent window's thread (composition is); every other call may come
 * from any thread. Creation is asynchronous: calls made before WebView2 is up are queued.
 */
@Suppress("TooManyFunctions") // One override per NativeWebView member, plus the Windows-only calls.
internal class WindowsWebView2NativeWebView(
    parentHwnd: Long,
    customUserAgent: String? = null,
    dataDirectory: String? = null,
    initScript: String? = null,
    /** JS bridge bootstrap injected at document start in all frames. */
    jsBridgeScript: String? = null,
    incognito: Boolean = false,
    enableDevtools: Boolean = false,
    javascriptEnabled: Boolean = true,
    zoomLevel: Double = 1.0,
    transparent: Boolean = false,
    backgroundColor: Color = Color.White,
) : NativeWebView() {
    private val handle: Long =
        if (!WebView2WindowsBridge.isLoaded || parentHwnd == 0L) {
            0L
        } else {
            WebView2WindowsBridge.nativeCreate(
                parentHwnd = parentHwnd,
                userAgent = customUserAgent?.trim()?.takeIf { it.isNotEmpty() },
                dataDirectory = (dataDirectory?.trim()?.takeIf { it.isNotEmpty() } ?: defaultDataDirectory()),
                initScript = initScript?.trim()?.takeIf { it.isNotEmpty() },
                jsBridgeScript = jsBridgeScript?.trim()?.takeIf { it.isNotEmpty() },
                incognito = incognito,
                enableDevtools = enableDevtools,
                javascriptEnabled = javascriptEnabled,
                zoomLevel = zoomLevel,
                transparent = transparent,
                backgroundArgb = backgroundColor.toArgb(),
            )
        }

    @Volatile private var released = false

    /** False when WebView2 could not be set up here (no runtime, no window): the view stays empty. */
    val isCreated: Boolean get() = handle != 0L

    /**
     * The view for `NativeView`. With [keepAlive] (a backend the app keeps, #1033) its disposal
     * takes it out of sight: WebView2 draws in a DComp visual of the window, which `NativeView`
     * leaving does not remove. It is moved off the window at its size, so the page is not laid out
     * again; the next `NativeView` places it.
     */
    fun asPlatformView(keepAlive: Boolean): NucleusPlatformView.HWnd =
        object : NucleusPlatformView.HWnd {
            override val hwndHandle: Long = 0L

            @Volatile private var widthPxShown = 1

            @Volatile private var heightPxShown = 1

            override fun setBounds(
                xPx: Int,
                yPx: Int,
                widthPx: Int,
                heightPx: Int,
            ) {
                widthPxShown = widthPx
                heightPxShown = heightPx
                if (live()) WebView2WindowsBridge.nativeSetBounds(handle, xPx, yPx, widthPx, heightPx)
            }

            override fun setCornerRadius(radiusPx: Float) {
                if (live()) WebView2WindowsBridge.nativeSetCornerRadius(handle, radiusPx)
            }

            // The lifecycle is NativeWebView.destroy()'s; NativeView calls this too.
            override fun dispose() {
                val w = widthPxShown
                val h = heightPxShown
                if (keepAlive && live()) WebView2WindowsBridge.nativeSetBounds(handle, -w, -h, w, h)
            }
        }

    private fun live(): Boolean = handle != 0L && !released

    override fun isReady(): Boolean = live() && !WebView2WindowsBridge.hasFailed(handle)

    override fun creationFailure(): WebViewError? =
        WebView2WindowsBridge.failure(handle)?.let { hr ->
            WebViewError(
                code = hr,
                description = "WebView2 could not be created (HRESULT 0x%08X)".format(hr),
                isFromMainFrame = true,
            )
        }

    override fun isLoading(): Boolean = live() && WebView2WindowsBridge.nativeIsLoading(handle)

    override fun getCurrentUrl(): String? = if (live()) WebView2WindowsBridge.nativeCurrentUrl(handle) else null

    override fun getTitle(): String? = if (live()) WebView2WindowsBridge.nativeGetTitle(handle) else null

    override fun canGoBack(): Boolean = live() && WebView2WindowsBridge.nativeCanGoBack(handle)

    override fun canGoForward(): Boolean = live() && WebView2WindowsBridge.nativeCanGoForward(handle)

    override fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String>,
    ) {
        if (!live()) return
        val names = additionalHttpHeaders.keys.toTypedArray().takeIf { it.isNotEmpty() }
        val values = additionalHttpHeaders.values.toTypedArray().takeIf { it.isNotEmpty() }
        WebView2WindowsBridge.nativeLoadUrl(handle, url, names, values)
    }

    override fun loadHtml(html: String) {
        loadHtml(html, null)
    }

    /**
     * Loads [html] with [baseUrl] as its URL (relative links, origin, Referer of its subresources),
     * served from memory. A data: URL when [baseUrl] is null or not http(s).
     */
    internal fun loadHtml(
        html: String,
        baseUrl: String?,
    ) {
        if (live()) WebView2WindowsBridge.nativeLoadHtml(handle, html, normalizeServedBaseUrl(baseUrl))
    }

    override fun goBack() {
        if (live()) WebView2WindowsBridge.nativeGoBack(handle)
    }

    override fun goForward() {
        if (live()) WebView2WindowsBridge.nativeGoForward(handle)
    }

    override fun reload() {
        if (live()) WebView2WindowsBridge.nativeReload(handle)
    }

    override fun stopLoading() {
        if (live()) WebView2WindowsBridge.nativeStopLoading(handle)
    }

    override fun evaluateJavaScript(
        script: String,
        callback: (String) -> Unit,
    ) {
        if (!live()) return callback("")
        val id = WebView2WindowsBridge.request<String>(handle) { callback(it ?: "") }
        WebView2WindowsBridge.nativeEvaluateJavaScript(handle, id, script)
        // A release racing the call above answered every waiter of the view; this one too.
        if (released) WebView2WindowsBridge.clearHandle(handle)
    }

    override fun completedNavigations(): Long =
        if (live()) WebView2WindowsBridge.nativeCompletedNavigations(handle) else -1

    override fun drainLoadErrors(): List<Pair<Long, WebViewError>> =
        if (live()) WebView2WindowsBridge.drainLoadErrors(handle) else emptyList()

    override fun drainIpcMessages(): List<String> =
        if (live()) WebView2WindowsBridge.drainIpcMessages(handle) else emptyList()

    override fun addNavigateListener(listener: (String) -> Boolean) {
        if (live()) WebView2WindowsBridge.addNavigateListener(handle, listener)
    }

    override fun removeNavigateListener(listener: (String) -> Boolean) {
        if (handle != 0L) WebView2WindowsBridge.removeNavigateListener(handle, listener)
    }

    override fun captureScreenshotNative(): ByteArray? = null

    suspend fun captureScreenshotAsync(): ByteArray? =
        await { id -> WebView2WindowsBridge.nativeCaptureScreenshot(handle, id) }

    /** The cookies of [url] as JSON, or null when the request failed. */
    suspend fun getCookiesJson(url: String): String? =
        await { id -> WebView2WindowsBridge.nativeGetCookies(handle, id, url) }

    /** Returns once WebView2 stored the cookie (false when it refused it). */
    suspend fun setCookie(
        name: String,
        value: String,
        domain: String?,
        path: String?,
        secure: Boolean,
        httpOnly: Boolean,
        expiresMs: Long,
        sameSite: String?,
    ): Boolean =
        await<String> { id ->
            WebView2WindowsBridge.nativeSetCookie(
                handle,
                id,
                name,
                value,
                domain,
                path,
                secure,
                httpOnly,
                expiresMs,
                sameSite,
            )
        } != null

    /** Removes the cookies of [url], or all of them when [url] is null; returns once done. */
    suspend fun removeCookies(url: String?): Boolean =
        await<String> { id -> WebView2WindowsBridge.nativeRemoveCookies(handle, id, url) } != null

    private suspend fun <T> await(send: (Long) -> Unit): T? {
        if (!live()) return null
        val deferred = CompletableDeferred<T?>()
        val id = WebView2WindowsBridge.request<T>(handle) { deferred.complete(it) }
        send(id)
        if (released) WebView2WindowsBridge.clearHandle(handle)
        return deferred.await()
    }

    fun setZoomLevel(zoom: Double) {
        if (live()) WebView2WindowsBridge.nativeSetZoomLevel(handle, zoom)
    }

    override fun openDevTools() {
        if (live()) WebView2WindowsBridge.nativeOpenDevTools(handle)
    }

    // WebView2 has no API to close the DevTools window.
    override fun closeDevTools() = Unit

    override fun focus() {
        if (live()) WebView2WindowsBridge.nativeFocus(handle)
    }

    override fun destroy() {
        if (handle == 0L || released) return
        released = true
        WebView2WindowsBridge.nativeRelease(handle)
        WebView2WindowsBridge.clearHandle(handle)
    }

    private companion object {
        /**
         * WebView2's own default is `<exe>.WebView2` next to the executable: next to `java.exe`
         * in the JDK during development, and inside Program Files, where the app cannot
         * write, once installed per machine. The app's local data folder instead.
         */
        fun defaultDataDirectory(): String? {
            val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: return null
            val app = runCatching { NucleusApp.appId }.getOrNull()?.takeIf { it.isNotBlank() } ?: "nucleus"
            return File(File(local, app), "WebView2").path
        }
    }
}

/**
 * [baseUrl] as WebView2 requests it (lower-case scheme and host, `/` for an empty path), so the
 * page served under it is found by exact match; null when it is not an http(s) URL.
 */
internal fun normalizeServedBaseUrl(baseUrl: String?): String? {
    val match = baseUrlPattern.matchEntire(baseUrl?.trim() ?: return null) ?: return null
    val (scheme, authority, rest) = match.destructured
    val path = rest.substringBefore('#').ifEmpty { "/" }.let { if (it.startsWith('/')) it else "/$it" }
    return "${scheme.lowercase()}://${authority.lowercase()}$path"
}

private val baseUrlPattern = Regex("""(?i)(https?)://([^/?#]+)(.*)""")
