package dev.nucleusframework.webview.web.linux

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.graalvm.annotations.NativeImageAccess.Member
import dev.nucleusframework.webview.permission.WebPermissionRequest
import dev.nucleusframework.webview.permission.WebPermissionResource
import dev.nucleusframework.webview.util.KLogger
import dev.nucleusframework.webview.web.WebViewError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * JNI bridge to the WebKitGTK backend (`webview_*.c`).
 *
 * Any thread may call in: the native side runs GTK and WebKit work on the GTK thread (Tao's
 * event loop) and answers the getters from state cached there. Handles are registry ids, so a
 * call on a released view does nothing. Requests that answer carry an id; each answer completes
 * exactly one waiter, and every waiter of a view is answered (null) when the view is released.
 */
@Suppress("TooManyFunctions") // One entry per JNI function and callback: the native side defines the surface.
@NativeImageAccess(jni = true, members = [Member.METHODS, Member.FIELDS])
internal object WebKitLinuxBridge {
    val isLoaded: Boolean = NativeLibraryLoader.load("nucleus_webview", WebKitLinuxBridge::class.java)

    private class Pending(
        val handle: Long,
        val complete: (Any?) -> Unit,
    )

    private const val PERMISSION_CAMERA = 1 shl 0
    private const val PERMISSION_MICROPHONE = 1 shl 1
    private const val PERMISSION_DISPLAY_CAPTURE = 1 shl 2

    private val nextRequest = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, Pending>()
    private val navigateListeners = ConcurrentHashMap<Long, CopyOnWriteArrayList<(String) -> Boolean>>()
    private val permissionHandlers = ConcurrentHashMap<Long, (WebPermissionRequest) -> Unit>()
    private val ipcQueues = ConcurrentHashMap<Long, ConcurrentLinkedQueue<String>>()
    private val loadErrors = ConcurrentHashMap<Long, ConcurrentLinkedQueue<Pair<Long, WebViewError>>>()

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
            .onFailure { KLogger.e(it, tag = "WebKitGTK") { "a WebView callback threw" } }
    }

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

    fun setPermissionHandler(
        handle: Long,
        handler: ((WebPermissionRequest) -> Unit)?,
    ) {
        if (handler != null) {
            permissionHandlers[handle] = handler
        } else {
            permissionHandlers.remove(handle)
        }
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
        permissionHandlers.remove(handle)
        ipcQueues.remove(handle)
        loadErrors.remove(handle)
        pending.entries
            .filter { it.value.handle == handle }
            .forEach { answer(it.key, null) }
    }

    // ── Callbacks from native (JNI, GTK thread) ────────────────────────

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
                .onFailure { KLogger.e(it, tag = "WebKitGTK") { "a navigation listener threw for $url" } }
                .getOrDefault(true)
        }
    }

    /**
     * Dispatches a WebKitGTK media permission request to the registered handler; returns false
     * when no handler is installed or no recognized resource was requested (WebKitGTK denies it).
     */
    @JvmStatic
    @NativeImageAccess(jni = true)
    fun nativeOnPermissionRequest(
        handle: Long,
        requestId: Long,
        origin: String,
        resourcesMask: Int,
    ): Boolean {
        val handler = permissionHandlers[handle] ?: return false
        val resources = decodePermissionResources(resourcesMask)
        if (resources.isEmpty()) return false
        val request =
            object : WebPermissionRequest {
                private val decided = AtomicBoolean(false)

                override val origin: String = origin
                override val resources: Set<WebPermissionResource> = resources

                override fun grant() {
                    if (decided.compareAndSet(false, true)) {
                        nativeRespondPermissionRequest(handle, requestId, true)
                    }
                }

                override fun deny() {
                    if (decided.compareAndSet(false, true)) {
                        nativeRespondPermissionRequest(handle, requestId, false)
                    }
                }
            }
        runCatching { handler(request) }.onFailure {
            KLogger.e(it, tag = "WebKitGTK") { "a permission request handler threw for $origin" }
            request.deny()
        }
        return true
    }

    internal fun decodePermissionResources(mask: Int): Set<WebPermissionResource> =
        buildSet {
            if (mask and PERMISSION_CAMERA != 0) add(WebPermissionResource.Camera)
            if (mask and PERMISSION_MICROPHONE != 0) add(WebPermissionResource.Microphone)
            if (mask and PERMISSION_DISPLAY_CAPTURE != 0) add(WebPermissionResource.DisplayCapture)
        }

    /**
     * [json] is what the page passed to `window.ipc.postMessage`, as JSON: JavaScriptCore escapes
     * U+0000 and lone surrogates there, which a C string would have lost.
     */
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

    /** A main-frame load failed; [navigation] is the count of finished navigations it made. */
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
        json: String?,
    ) = answer(requestId, json)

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

    // ── Native methods ────────────────────────────────────────────────

    /**
     * GTK thread only; returns 0 when no view can be made. Views on the same [dataDirectory]
     * share one web context (network process, cookie jar); incognito views share an ephemeral one.
     */
    @JvmStatic
    external fun nativeCreate(
        userAgent: String?,
        dataDirectory: String?,
        cacheDirectory: String?,
        initScript: String?,
        jsBridgeScript: String?,
        incognito: Boolean,
        enableDevtools: Boolean,
        javascriptEnabled: Boolean,
        zoomLevel: Double,
        backgroundArgb: Int,
    ): Long

    /** GTK thread only: the `GtkWidget*` with a reference of its own, released by [nativeReleaseWidget]. */
    @JvmStatic external fun nativeRetainWidget(handle: Long): Long

    @JvmStatic external fun nativeReleaseWidget(widget: Long)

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
        baseUrl: String?,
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

    @JvmStatic external fun nativeCompletedNavigations(handle: Long): Long

    @JvmStatic external fun nativeSetZoomLevel(
        handle: Long,
        zoom: Double,
    )

    @JvmStatic external fun nativeFocus(handle: Long)

    @JvmStatic external fun nativeOpenDevTools(handle: Long)

    @JvmStatic external fun nativeCloseDevTools(handle: Long)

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

    /** Removes the cookies [url] would carry, or every cookie of the store when [url] is null. */
    @JvmStatic external fun nativeRemoveCookies(
        handle: Long,
        requestId: Long,
        url: String?,
    )

    @JvmStatic external fun nativeCaptureScreenshot(
        handle: Long,
        requestId: Long,
    )

    @JvmStatic external fun nativeRespondPermissionRequest(
        handle: Long,
        requestId: Long,
        granted: Boolean,
    )
}
