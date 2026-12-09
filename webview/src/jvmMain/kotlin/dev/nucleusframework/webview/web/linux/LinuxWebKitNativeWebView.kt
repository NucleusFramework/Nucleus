package dev.nucleusframework.webview.web.linux

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.nucleusframework.core.runtime.NucleusApp
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.graalvm.annotations.NativeImageAccess.Member
import dev.nucleusframework.webview.permission.WebPermissionRequest
import dev.nucleusframework.webview.web.NativeWebView
import dev.nucleusframework.webview.web.WebViewError
import dev.nucleusframework.window.tao.NucleusPlatformView
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Linux [NativeWebView] backed by a WebKitGTK `WebKitWebView`, embedded through Nucleus
 * `NativeView` (Wayland: the Compose surface leaves a hole over the widget).
 *
 * Must be created on the GTK thread (composition is); every other call may come from any
 * thread. Without the native library, or off the GTK thread, no view is made and the WebView
 * stays empty ([isCreated] is false).
 */
@Suppress("TooManyFunctions") // One override per NativeWebView member, plus the Linux-only calls.
@NativeImageAccess(members = [Member.CONSTRUCTORS, Member.METHODS, Member.FIELDS])
internal class LinuxWebKitNativeWebView(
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
        if (!WebKitLinuxBridge.isLoaded) {
            0L
        } else {
            val userDirectory = dataDirectory?.trim()?.takeIf { it.isNotEmpty() }
            WebKitLinuxBridge.nativeCreate(
                userAgent = customUserAgent?.trim()?.takeIf { it.isNotEmpty() },
                dataDirectory = userDirectory ?: defaultDirectory("XDG_DATA_HOME", ".local/share"),
                cacheDirectory = if (userDirectory == null) defaultDirectory("XDG_CACHE_HOME", ".cache") else null,
                initScript = initScript?.trim()?.takeIf { it.isNotEmpty() },
                jsBridgeScript = jsBridgeScript?.trim()?.takeIf { it.isNotEmpty() },
                incognito = incognito,
                enableDevtools = enableDevtools,
                javascriptEnabled = javascriptEnabled,
                zoomLevel = zoomLevel,
                backgroundArgb = (if (transparent) backgroundColor else backgroundColor.copy(alpha = 1f)).toArgb(),
            )
        }

    @Volatile private var released = false

    /** False when no WebKitWebView could be made: the view stays empty. */
    val isCreated: Boolean get() = handle != 0L

    /**
     * The widget for `NativeView`. It holds a reference until `NativeView` disposes it, which
     * comes after `NativeView` removed it from the window: NativeView takes no reference, and the
     * removal dropped the last one under the host.
     */
    fun asPlatformView(): NucleusPlatformView.GtkWidget {
        val widget = if (live()) WebKitLinuxBridge.nativeRetainWidget(handle) else 0L
        val disposed = AtomicBoolean(false)
        return object : NucleusPlatformView.GtkWidget {
            override val gtkWidgetHandle: Long = widget

            override fun dispose() {
                if (widget != 0L && disposed.compareAndSet(false, true)) WebKitLinuxBridge.nativeReleaseWidget(widget)
            }
        }
    }

    private fun live(): Boolean = handle != 0L && !released

    override fun isReady(): Boolean = live()

    override fun isLoading(): Boolean = live() && WebKitLinuxBridge.nativeIsLoading(handle)

    override fun completedNavigations(): Long = if (live()) WebKitLinuxBridge.nativeCompletedNavigations(handle) else -1

    override fun drainLoadErrors(): List<Pair<Long, WebViewError>> =
        if (live()) WebKitLinuxBridge.drainLoadErrors(handle) else emptyList()

    override fun getCurrentUrl(): String? = if (live()) WebKitLinuxBridge.nativeCurrentUrl(handle) else null

    override fun getTitle(): String? = if (live()) WebKitLinuxBridge.nativeGetTitle(handle) else null

    override fun canGoBack(): Boolean = live() && WebKitLinuxBridge.nativeCanGoBack(handle)

    override fun canGoForward(): Boolean = live() && WebKitLinuxBridge.nativeCanGoForward(handle)

    override fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String>,
    ) {
        if (!live()) return
        val names = additionalHttpHeaders.keys.toTypedArray().takeIf { it.isNotEmpty() }
        val values = additionalHttpHeaders.values.toTypedArray().takeIf { it.isNotEmpty() }
        WebKitLinuxBridge.nativeLoadUrl(handle, url, names, values)
    }

    override fun loadHtml(html: String) = loadHtml(html, null)

    /** Loads [html] with [baseUrl] as its URL (relative links, origin), `about:blank` when null. */
    fun loadHtml(
        html: String,
        baseUrl: String?,
    ) {
        if (live()) WebKitLinuxBridge.nativeLoadHtml(handle, html, baseUrl)
    }

    override fun goBack() {
        if (live()) WebKitLinuxBridge.nativeGoBack(handle)
    }

    override fun goForward() {
        if (live()) WebKitLinuxBridge.nativeGoForward(handle)
    }

    override fun reload() {
        if (live()) WebKitLinuxBridge.nativeReload(handle)
    }

    override fun stopLoading() {
        if (live()) WebKitLinuxBridge.nativeStopLoading(handle)
    }

    override fun evaluateJavaScript(
        script: String,
        callback: (String) -> Unit,
    ) {
        if (!live()) return callback("")
        val id = WebKitLinuxBridge.request<String>(handle) { callback(it ?: "") }
        WebKitLinuxBridge.nativeEvaluateJavaScript(handle, id, script)
        // A release racing the call above answered every waiter of the view; this one too.
        if (released) WebKitLinuxBridge.clearHandle(handle)
    }

    override fun drainIpcMessages(): List<String> =
        if (live()) WebKitLinuxBridge.drainIpcMessages(handle) else emptyList()

    override fun addNavigateListener(listener: (String) -> Boolean) {
        if (live()) WebKitLinuxBridge.addNavigateListener(handle, listener)
    }

    override fun removeNavigateListener(listener: (String) -> Boolean) {
        if (handle != 0L) WebKitLinuxBridge.removeNavigateListener(handle, listener)
    }

    override fun setPermissionRequestHandler(handler: ((WebPermissionRequest) -> Unit)?) {
        if (handler != null && live()) {
            WebKitLinuxBridge.setPermissionHandler(handle, handler)
        } else if (handle != 0L) {
            WebKitLinuxBridge.setPermissionHandler(handle, null)
        }
    }

    override fun captureScreenshotNative(): ByteArray? = null

    suspend fun captureScreenshotAsync(): ByteArray? =
        await { id -> WebKitLinuxBridge.nativeCaptureScreenshot(handle, id) }

    /** The cookies a request to [url] would carry, as JSON, or null when the request failed. */
    suspend fun getCookiesJson(url: String): String? =
        await { id -> WebKitLinuxBridge.nativeGetCookies(handle, id, url) }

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
            WebKitLinuxBridge.nativeSetCookie(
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
        await<String> { id -> WebKitLinuxBridge.nativeRemoveCookies(handle, id, url) } != null

    private suspend fun <T> await(send: (Long) -> Unit): T? {
        if (!live()) return null
        val deferred = CompletableDeferred<T?>()
        val id = WebKitLinuxBridge.request<T>(handle) { deferred.complete(it) }
        send(id)
        if (released) WebKitLinuxBridge.clearHandle(handle)
        return deferred.await()
    }

    fun setZoomLevel(zoom: Double) {
        if (live()) WebKitLinuxBridge.nativeSetZoomLevel(handle, zoom)
    }

    override fun openDevTools() {
        if (live()) WebKitLinuxBridge.nativeOpenDevTools(handle)
    }

    override fun closeDevTools() {
        if (live()) WebKitLinuxBridge.nativeCloseDevTools(handle)
    }

    override fun focus() {
        if (live()) WebKitLinuxBridge.nativeFocus(handle)
    }

    override fun destroy() {
        if (handle == 0L || released) return
        released = true
        WebKitLinuxBridge.nativeRelease(handle)
        WebKitLinuxBridge.clearHandle(handle)
    }

    private companion object {
        /**
         * The default profile, `<base>/<appId>/webkitgtk` under the XDG data or cache home (the
         * Flatpak sandbox points those inside the app's own directory). WebKitGTK's own default
         * is shared by every program named the same, `java` in development.
         */
        fun defaultDirectory(
            variable: String,
            fallback: String,
        ): String? {
            val base =
                System.getenv(variable)?.takeIf { it.isNotBlank() }
                    ?: System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { File(it, fallback).path }
                    ?: return null
            val app = runCatching { NucleusApp.appId }.getOrNull()?.takeIf { it.isNotBlank() } ?: "nucleus"
            return File(File(base, app), "webkitgtk").path
        }
    }
}
