package dev.nucleusframework.webview.web.macos

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.graalvm.annotations.NativeImageAccess.Member
import dev.nucleusframework.webview.util.KLogger
import dev.nucleusframework.webview.web.NativeWebView
import dev.nucleusframework.webview.web.WebViewError
import dev.nucleusframework.window.tao.NucleusPlatformView
import kotlinx.coroutines.CompletableDeferred
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * macOS [NativeWebView] backed by a WKWebView, embedded through Nucleus `NativeView`.
 *
 * Must be created on the main thread (composition is); every other call may come from any
 * thread. Without the native library, or off the main thread, no view is made and the
 * WebView stays empty ([isCreated] is false).
 */
@Suppress("TooManyFunctions") // One override per NativeWebView member, plus the macOS-only calls.
@NativeImageAccess(members = [Member.CONSTRUCTORS, Member.METHODS, Member.FIELDS])
internal class MacOsWebKitNativeWebView(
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
        if (!WebKitMacOsBridge.isLoaded) {
            0L
        } else {
            WebKitMacOsBridge.nativeCreate(
                userAgent = customUserAgent?.trim()?.takeIf { it.isNotEmpty() },
                dataStoreId = dataStoreId(dataDirectory?.trim()?.takeIf { it.isNotEmpty() }),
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

    /** False when no WKWebView could be made: the view stays empty. */
    val isCreated: Boolean get() = handle != 0L

    /**
     * The view for `NativeView`. It holds the `NSView` until `NativeView` disposes it, which
     * comes after `NativeView` removed it from its window: [destroy] runs first when the
     * WebView leaves the composition, and releasing the view there freed it under the host.
     */
    fun asPlatformView(): NucleusPlatformView.NsView {
        val nsView = if (live()) WebKitMacOsBridge.nativeRetainNsView(handle) else 0L
        val disposed = AtomicBoolean(false)
        return object : NucleusPlatformView.NsView {
            override val nsViewHandle: Long = nsView

            override fun dispose() {
                if (nsView != 0L && disposed.compareAndSet(false, true)) WebKitMacOsBridge.nativeReleaseNsView(nsView)
            }
        }
    }

    private fun live(): Boolean = handle != 0L && !released

    override fun isReady(): Boolean = live()

    override fun isLoading(): Boolean = live() && WebKitMacOsBridge.nativeIsLoading(handle)

    override fun completedNavigations(): Long = if (live()) WebKitMacOsBridge.nativeCompletedNavigations(handle) else -1

    override fun drainLoadErrors(): List<Pair<Long, WebViewError>> =
        if (live()) WebKitMacOsBridge.drainLoadErrors(handle) else emptyList()

    override fun getCurrentUrl(): String? = if (live()) WebKitMacOsBridge.nativeCurrentUrl(handle) else null

    override fun getTitle(): String? = if (live()) WebKitMacOsBridge.nativeGetTitle(handle) else null

    override fun canGoBack(): Boolean = live() && WebKitMacOsBridge.nativeCanGoBack(handle)

    override fun canGoForward(): Boolean = live() && WebKitMacOsBridge.nativeCanGoForward(handle)

    override fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String>,
    ) {
        if (!live()) return
        val names = additionalHttpHeaders.keys.toTypedArray().takeIf { it.isNotEmpty() }
        val values = additionalHttpHeaders.values.toTypedArray().takeIf { it.isNotEmpty() }
        WebKitMacOsBridge.nativeLoadUrl(handle, url, names, values)
    }

    override fun loadHtml(html: String) = loadHtml(html, null)

    /** Loads [html] with [baseUrl] as its URL (relative links, origin), `about:blank` when null. */
    fun loadHtml(
        html: String,
        baseUrl: String?,
    ) {
        if (live()) WebKitMacOsBridge.nativeLoadHtml(handle, html, baseUrl)
    }

    override fun goBack() {
        if (live()) WebKitMacOsBridge.nativeGoBack(handle)
    }

    override fun goForward() {
        if (live()) WebKitMacOsBridge.nativeGoForward(handle)
    }

    override fun reload() {
        if (live()) WebKitMacOsBridge.nativeReload(handle)
    }

    override fun stopLoading() {
        if (live()) WebKitMacOsBridge.nativeStopLoading(handle)
    }

    override fun evaluateJavaScript(
        script: String,
        callback: (String) -> Unit,
    ) {
        if (!live()) return callback("")
        val id = WebKitMacOsBridge.request<String>(handle) { callback(it ?: "") }
        WebKitMacOsBridge.nativeEvaluateJavaScript(handle, id, script)
        // A release racing the call above answered every waiter of the view; this one too.
        if (released) WebKitMacOsBridge.clearHandle(handle)
    }

    override fun drainIpcMessages(): List<String> =
        if (live()) WebKitMacOsBridge.drainIpcMessages(handle) else emptyList()

    override fun addNavigateListener(listener: (String) -> Boolean) {
        if (live()) WebKitMacOsBridge.addNavigateListener(handle, listener)
    }

    override fun removeNavigateListener(listener: (String) -> Boolean) {
        if (handle != 0L) WebKitMacOsBridge.removeNavigateListener(handle, listener)
    }

    override fun captureScreenshotNative(): ByteArray? = null

    suspend fun captureScreenshotAsync(): ByteArray? =
        await { id -> WebKitMacOsBridge.nativeCaptureScreenshot(handle, id) }

    /** The cookies a request to [url] would carry, as JSON, or null when the request failed. */
    suspend fun getCookiesJson(url: String): String? =
        await { id -> WebKitMacOsBridge.nativeGetCookies(handle, id, url) }

    /** Returns once WebKit stored the cookie (false when it refused it). */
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
            WebKitMacOsBridge.nativeSetCookie(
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
        await<String> { id -> WebKitMacOsBridge.nativeRemoveCookies(handle, id, url) } != null

    private suspend fun <T> await(send: (Long) -> Unit): T? {
        if (!live()) return null
        val deferred = CompletableDeferred<T?>()
        val id = WebKitMacOsBridge.request<T>(handle) { deferred.complete(it) }
        send(id)
        if (released) WebKitMacOsBridge.clearHandle(handle)
        return deferred.await()
    }

    fun setZoomLevel(zoom: Double) {
        if (live()) WebKitMacOsBridge.nativeSetZoomLevel(handle, zoom)
    }

    /** WebKit cannot open the Web Inspector itself: this makes the page inspectable (Safari's Develop menu). */
    override fun openDevTools() {
        if (live()) WebKitMacOsBridge.nativeSetInspectable(handle, true)
    }

    // WebKit has no API to close the Web Inspector.
    override fun closeDevTools() = Unit

    override fun focus() {
        if (live()) WebKitMacOsBridge.nativeFocus(handle)
    }

    override fun destroy() {
        if (handle == 0L || released) return
        released = true
        WebKitMacOsBridge.nativeRelease(handle)
        WebKitMacOsBridge.clearHandle(handle)
    }

    private companion object {
        /** First macOS with `WKWebsiteDataStore.dataStoreForIdentifier`. */
        private const val DATA_STORE_BY_ID_MACOS = 14

        private val warnedDataDirectory = AtomicBoolean(false)

        /**
         * WebKit keeps its stores where it decides; an app only picks one by UUID (macOS 14+).
         * A data directory therefore names a store of its own, derived from the path, not a folder.
         */
        fun dataStoreId(dataDirectory: String?): String? {
            dataDirectory ?: return null
            val osMajor =
                System
                    .getProperty("os.version")
                    .orEmpty()
                    .substringBefore('.')
                    .toIntOrNull() ?: 0
            if (osMajor < DATA_STORE_BY_ID_MACOS && warnedDataDirectory.compareAndSet(false, true)) {
                KLogger.w(tag = "WKWebView") { "dataDirectory needs macOS 14; the default website data store is used" }
            }
            return UUID.nameUUIDFromBytes("nucleus.webview:$dataDirectory".toByteArray()).toString()
        }
    }
}
