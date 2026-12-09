package dev.nucleusframework.webview.web.windows

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.graalvm.annotations.NativeImageAccess.Member
import dev.nucleusframework.webview.util.KLogger
import dev.nucleusframework.webview.web.WebViewError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * JNI bridge to the WebView2 backend (`webview_*.cpp`: CompositionController + DirectComposition).
 *
 * Any thread may call in: the native side runs the work on the window's thread. Requests that
 * answer carry an id; each answer completes exactly one waiter, and every waiter of a view is
 * answered (empty) when the view is released or fails to come up.
 */
@Suppress("TooManyFunctions") // One entry per JNI function and callback: the native side defines the surface.
@NativeImageAccess(jni = true, members = [Member.METHODS, Member.FIELDS])
internal object WebView2WindowsBridge {
    val isLoaded: Boolean =
        NativeLibraryLoader.load(
            "nucleus_webview",
            WebView2WindowsBridge::class.java,
            sidecarFiles = listOf("WebView2Loader.dll"),
        )

    private class Pending(
        val handle: Long,
        val complete: (Any?) -> Unit,
    )

    private val nextRequest = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, Pending>()
    private val navigateListeners = ConcurrentHashMap<Long, CopyOnWriteArrayList<(String) -> Boolean>>()
    private val ipcQueues = ConcurrentHashMap<Long, ConcurrentLinkedQueue<String>>()
    private val loadErrors = ConcurrentHashMap<Long, ConcurrentLinkedQueue<Pair<Long, WebViewError>>>()
    private val failed = ConcurrentHashMap<Long, Int>()

    /** Registers a waiter and returns its request id; [complete] runs once, with null on failure. */
    fun <T> request(
        handle: Long,
        complete: (T?) -> Unit,
    ): Long {
        val id = nextRequest.getAndIncrement()
        @Suppress("UNCHECKED_CAST")
        pending[id] = Pending(handle) { complete(it as T?) }
        return id
    }

    private fun answer(
        id: Long,
        value: Any?,
    ) {
        val waiter = pending.remove(id) ?: return
        runCatching { waiter.complete(value) }
            .onFailure { KLogger.e(it, tag = "WebView2") { "a WebView callback threw" } }
    }

    fun hasFailed(handle: Long): Boolean = failed.containsKey(handle)

    /** The HRESULT the creation of [handle] failed with, if it did. */
    fun failure(handle: Long): Int? = failed[handle]

    fun addNavigateListener(
        handle: Long,
        listener: (String) -> Boolean,
    ) {
        navigateListeners.getOrPut(handle) { CopyOnWriteArrayList() }.add(listener)
    }

    fun removeNavigateListener(
        handle: Long,
        listener: (String) -> Boolean,
    ) {
        navigateListeners[handle]?.remove(listener)
    }

    fun drainIpcMessages(handle: Long): List<String> {
        val queue = ipcQueues[handle] ?: return emptyList()
        return buildList {
            while (true) add(queue.poll() ?: break)
        }
    }

    fun drainLoadErrors(handle: Long): List<Pair<Long, WebViewError>> {
        val queue = loadErrors[handle] ?: return emptyList()
        return buildList {
            while (true) add(queue.poll() ?: break)
        }
    }

    /** Forgets [handle] and answers every request still waiting on it. */
    fun clearHandle(handle: Long) {
        navigateListeners.remove(handle)
        ipcQueues.remove(handle)
        loadErrors.remove(handle)
        failed.remove(handle)
        pending.entries
            .filter { it.value.handle == handle }
            .forEach { answer(it.key, null) }
    }

    // ── Callbacks from native (JNI, UI thread) ─────────────────────────

    /** Every listener must allow a navigation; a listener that throws allows it. */
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun nativeOnNavigate(
        handle: Long,
        url: String,
    ): Boolean {
        val listeners = navigateListeners[handle] ?: return true
        return listeners.all { listener ->
            runCatching { listener(url) }
                .onFailure { KLogger.e(it, tag = "WebView2") { "a navigation listener threw for $url" } }
                .getOrDefault(true)
        }
    }

    /** [json] is the message as WebView2's JSON: a string literal for what `window.ipc` posts. */
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun nativeOnIpcMessage(
        handle: Long,
        json: String,
    ) {
        val element = runCatching { Json.parseToJsonElement(json) }.getOrNull()
        val message = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: json
        ipcQueues.getOrPut(handle) { ConcurrentLinkedQueue() }.add(message)
    }

    /**
     * A main-frame load failed; [navigation] is the count of finished navigations it made, [code]
     * its `COREWEBVIEW2_WEB_ERROR_STATUS`.
     */
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun nativeOnLoadError(
        handle: Long,
        navigation: Long,
        code: Int,
        description: String,
    ) {
        val error = WebViewError(code = code, description = description, isFromMainFrame = true)
        loadErrors.getOrPut(handle) { ConcurrentLinkedQueue() }.add(navigation to error)
    }

    // `handle` is part of the JNI signature; the request id identifies the waiter.
    @Suppress("UnusedParameter")
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun nativeOnJsResult(
        handle: Long,
        requestId: Long,
        result: String?,
    ) = answer(requestId, result)

    // `handle` is part of the JNI signature; the request id identifies the waiter.
    @Suppress("UnusedParameter")
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun nativeOnCookiesResult(
        handle: Long,
        requestId: Long,
        json: String?,
    ) = answer(requestId, json)

    // `handle` is part of the JNI signature; the request id identifies the waiter.
    @Suppress("UnusedParameter")
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun nativeOnScreenshotResult(
        handle: Long,
        requestId: Long,
        png: ByteArray?,
    ) = answer(requestId, png)

    @JvmStatic
    @NativeImageAccess(jni = true)
    fun nativeOnCreateFailed(
        handle: Long,
        hresult: Int,
    ) {
        KLogger.e(tag = "WebView2") {
            "WebView2 could not be created (HRESULT 0x%08X); is the WebView2 Runtime installed?".format(hresult)
        }
        failed[handle] = hresult
        pending.entries
            .filter { it.value.handle == handle }
            .forEach { answer(it.key, null) }
    }

    // ── Native methods ────────────────────────────────────────────────

    /** Must run on the parent window's thread; returns 0 when no view can be made. */
    @JvmStatic
    external fun nativeCreate(
        parentHwnd: Long,
        userAgent: String?,
        dataDirectory: String?,
        initScript: String?,
        jsBridgeScript: String?,
        incognito: Boolean,
        enableDevtools: Boolean,
        javascriptEnabled: Boolean,
        zoomLevel: Double,
        transparent: Boolean,
        backgroundArgb: Int,
    ): Long

    @JvmStatic external fun nativeRelease(handle: Long)

    @JvmStatic external fun nativeLoadUrl(
        handle: Long,
        url: String,
        headerNames: Array<String>?,
        headerValues: Array<String>?,
    )

    @JvmStatic external fun nativeLoadHtml(
        handle: Long,
        html: String,
    )

    @JvmStatic external fun nativeGoBack(handle: Long)

    @JvmStatic external fun nativeGoForward(handle: Long)

    @JvmStatic external fun nativeReload(handle: Long)

    @JvmStatic external fun nativeStopLoading(handle: Long)

    @JvmStatic external fun nativeCanGoBack(handle: Long): Boolean

    @JvmStatic external fun nativeCanGoForward(handle: Long): Boolean

    @JvmStatic external fun nativeCurrentUrl(handle: Long): String?

    @JvmStatic external fun nativeGetTitle(handle: Long): String?

    @JvmStatic external fun nativeIsLoading(handle: Long): Boolean

    /** Main-frame navigations that ended, or -1 for a released view. */
    @JvmStatic external fun nativeCompletedNavigations(handle: Long): Long

    @JvmStatic external fun nativeSetZoomLevel(
        handle: Long,
        zoom: Double,
    )

    @JvmStatic external fun nativeFocus(handle: Long)

    @JvmStatic external fun nativeOpenDevTools(handle: Long)

    @JvmStatic external fun nativeEvaluateJavaScript(
        handle: Long,
        requestId: Long,
        script: String,
    )

    @JvmStatic external fun nativeGetCookies(
        handle: Long,
        requestId: Long,
        url: String,
    )

    @JvmStatic external fun nativeSetCookie(
        handle: Long,
        requestId: Long,
        name: String,
        value: String,
        domain: String?,
        path: String?,
        secure: Boolean,
        httpOnly: Boolean,
        expiresMs: Long,
        sameSite: String?,
    )

    /** Removes the cookies of [url], or every cookie of the profile when [url] is null. */
    @JvmStatic external fun nativeRemoveCookies(
        handle: Long,
        requestId: Long,
        url: String?,
    )

    @JvmStatic external fun nativeCaptureScreenshot(
        handle: Long,
        requestId: Long,
    )

    @JvmStatic external fun nativeSetBounds(
        handle: Long,
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
    )

    @JvmStatic external fun nativeSetCornerRadius(
        handle: Long,
        radiusPx: Float,
    )
}
