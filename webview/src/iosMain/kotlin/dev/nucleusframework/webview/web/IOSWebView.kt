@file:Suppress("ktlint:standard:no-wildcard-imports") // platform.Foundation is a whole cinterop namespace.

package dev.nucleusframework.webview.web

import dev.nucleusframework.webview.jsbridge.WKJsMessageHandler
import dev.nucleusframework.webview.jsbridge.WebViewJsBridge
import dev.nucleusframework.webview.util.KLogger
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.*
import platform.UIKit.UIImagePNGRepresentation
import platform.WebKit.WKSnapshotConfiguration
import platform.WebKit.WKWebView
import platform.posix.memcpy
import kotlin.coroutines.resume

internal const val IOS_JS_BRIDGE_HANDLER_NAME: String = "iosJsBridge"

internal class IOSWebView(
    override val nativeWebView: WKWebView,
    override val scope: CoroutineScope,
    override val webViewJsBridge: WebViewJsBridge?,
) : IWebView {
    init {
        initWebView()
    }

    private var hasLoaded = false

    /**
     * A `WKWebView` kept by the app coming back to a new composition (#1033) gets the state's
     * content again as its first load: skipped when it is what this view last loaded, so the page
     * the user left is the one they come back to.
     */
    override suspend fun loadContent(content: WebContent) {
        val isFirst = !hasLoaded
        hasLoaded = true
        if (content is WebContent.NavigatorOnly) return
        if (isFirst && IosLoadedContent[nativeWebView] == content) return
        IosLoadedContent[nativeWebView] = content
        super.loadContent(content)
    }

    override fun canGoBack(): Boolean = nativeWebView.canGoBack

    override fun canGoForward(): Boolean = nativeWebView.canGoForward

    override fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String>,
    ) {
        if (url.startsWith("file://")) {
            val fileURL = NSURL(string = url)
            if (fileURL != null && fileURL.isFileURL()) {
                val documentPaths =
                    NSSearchPathForDirectoriesInDomains(
                        NSDocumentDirectory,
                        NSUserDomainMask,
                        true,
                    ) as NSArray
                val readAccessURL =
                    if (documentPaths.count > 0u) {
                        val documentPath = documentPaths.objectAtIndex(0u) as? String
                        documentPath?.let { NSURL.fileURLWithPath(it) }
                    } else {
                        null
                    }

                if (readAccessURL != null) {
                    nativeWebView.loadFileURL(fileURL, readAccessURL)
                    return
                }
            }
        }

        val nsUrl = NSURL(string = url) ?: return
        val request = NSMutableURLRequest.requestWithURL(URL = nsUrl)
        additionalHttpHeaders.forEach { (key, value) ->
            request.setValue(
                value,
                forHTTPHeaderField = key,
            )
        }
        nativeWebView.loadRequest(request = request)
    }

    override suspend fun loadHtml(
        html: String?,
        baseUrl: String?,
        mimeType: String?,
        encoding: String?,
        historyUrl: String?,
    ) {
        if (html == null) return
        nativeWebView.loadHTMLString(
            string = html,
            baseURL = baseUrl?.let { NSURL.URLWithString(it) },
        )
    }

    override suspend fun loadHtmlFile(
        fileName: String,
        readType: WebViewFileReadType,
    ) {
        try {
            val normalized = fileName.removePrefix("/")
            val fileURL: NSURL
            val readAccessURL: NSURL?

            when (readType) {
                WebViewFileReadType.ASSET_RESOURCES -> {
                    val resourcePath =
                        NSBundle.mainBundle.resourcePath ?: ""

                    val candidates =
                        if (normalized.startsWith("compose-resources/") || normalized.startsWith("assets/")) {
                            listOf(normalized)
                        } else if (normalized.startsWith("composeResources/")) {
                            listOf(normalized)
                        } else {
                            listOf(
                                "compose-resources/files/$normalized",
                                "compose-resources/assets/$normalized",
                                "composeResources/files/$normalized",
                                "composeResources/assets/$normalized",
                                "assets/$normalized",
                                normalized,
                            )
                        }

                    val filePath =
                        candidates
                            .asSequence()
                            .map { "$resourcePath/$it" }
                            .firstOrNull { NSFileManager.defaultManager.fileExistsAtPath(it) }

                    if (filePath == null) {
                        val message = "Resource not found: ${candidates.joinToString()}"
                        KLogger.e(tag = "IOSWebView") { message }
                        loadHtml("<html><body>Error: $message</body></html>")
                        return
                    }

                    fileURL = NSURL.fileURLWithPath(filePath)

                    val parentDir = (filePath as NSString).stringByDeletingLastPathComponent()
                    readAccessURL =
                        if (parentDir.isNotBlank()) {
                            NSURL.fileURLWithPath(parentDir)
                        } else {
                            NSURL.fileURLWithPath(NSBundle.mainBundle.resourcePath!!)
                        }
                }

                WebViewFileReadType.COMPOSE_RESOURCE_FILES -> {
                    fileURL = NSURL(string = fileName) ?: return
                    val readAccessURLPath = (fileName as NSString).stringByDeletingLastPathComponent()
                    readAccessURL = NSURL(string = readAccessURLPath)
                }
            }

            if (!fileURL.isFileURL()) {
                KLogger.e(tag = "IOSWebView") { "Not a file URL: ${fileURL.absoluteString}" }
                loadHtml("<html><body>Error: Not a file URL: ${fileURL.absoluteString}</body></html>")
                return
            }

            if (readAccessURL?.path.isNullOrEmpty()) {
                KLogger.e(tag = "IOSWebView") {
                    "Cannot determine read access URL for ${fileURL.absoluteString}"
                }
                loadHtml(
                    "<html><body>Error: Cannot determine read access URL for ${fileURL.absoluteString}</body></html>",
                )
                return
            }

            nativeWebView.loadFileURL(fileURL, readAccessURL!!)
        } catch (e: Exception) {
            KLogger.e(e, tag = "IOSWebView") { "Error loading HTML file: $fileName (readType: $readType)" }
            val errorHtml =
                """
                <!DOCTYPE html>
                <html><head><title>Error</title></head>
                <body>
                    <h1>Error Loading File</h1>
                    <p>Could not load: $fileName (readType: $readType)</p>
                    <p>Error: ${e.message}</p>
                </body></html>
                """.trimIndent()
            loadHtml(errorHtml)
        }
    }

    override fun goBack() {
        nativeWebView.goBack()
    }

    override fun goForward() {
        nativeWebView.goForward()
    }

    override fun reload() {
        nativeWebView.reload()
    }

    override fun stopLoading() {
        nativeWebView.stopLoading()
    }

    @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
    override suspend fun captureScreenshotOrNull(): ByteArray? {
        return suspendCancellableCoroutine { continuation ->
            val configuration = WKSnapshotConfiguration()
            nativeWebView.takeSnapshotWithConfiguration(configuration) { image, error ->
                if (error != null) {
                    KLogger.e { "captureScreenshot error: $error" }
                    continuation.resume(null)
                    return@takeSnapshotWithConfiguration
                }
                if (image != null) {
                    val nsData = UIImagePNGRepresentation(image)
                    if (nsData == null) {
                        continuation.resume(null)
                        return@takeSnapshotWithConfiguration
                    }
                    val bytes = ByteArray(nsData.length.toInt())
                    bytes.usePinned { pinned ->
                        memcpy(pinned.addressOf(0), nsData.bytes, nsData.length)
                    }
                    continuation.resume(bytes)
                } else {
                    continuation.resume(null)
                }
            }
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    override fun evaluateJavaScript(
        script: String,
        callback: ((String) -> Unit)?,
    ) {
        nativeWebView.evaluateJavaScript(script) { result, error ->
            if (callback == null) return@evaluateJavaScript
            if (error != null) {
                KLogger.e { "evaluateJavaScript error: $error" }
                callback.invoke(error.localizedDescription())
            } else {
                callback.invoke(result?.toString() ?: "")
            }
        }
    }

    override fun injectJsBridge() {
        val bridge = webViewJsBridge ?: return
        super.injectJsBridge()

        val js =
            """
            if (window.${bridge.jsBridgeName} && window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.$IOS_JS_BRIDGE_HANDLER_NAME) {
              window.${bridge.jsBridgeName}.postMessage = function (message) {
                window.webkit.messageHandlers.$IOS_JS_BRIDGE_HANDLER_NAME.postMessage(message);
              };
            }
            """.trimIndent()
        evaluateJavaScript(js)
    }

    override fun initJsBridge(webViewJsBridge: WebViewJsBridge) {
        val jsMessageHandler = WKJsMessageHandler(webViewJsBridge)
        nativeWebView.configuration.userContentController.addScriptMessageHandler(
            scriptMessageHandler = jsMessageHandler,
            name = IOS_JS_BRIDGE_HANDLER_NAME,
        )
    }
}

/**
 * The content each `WKWebView` last loaded: one the app keeps outlives the composition that
 * loaded it (#1033). Held weakly, main thread only.
 */
@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
internal object IosLoadedContent {
    private val entries = mutableListOf<Pair<kotlin.native.ref.WeakReference<WKWebView>, WebContent>>()

    operator fun get(webView: WKWebView): WebContent? {
        entries.removeAll { it.first.get() == null }
        return entries.firstOrNull { it.first.get() === webView }?.second
    }

    operator fun set(
        webView: WKWebView,
        content: WebContent,
    ) {
        entries.removeAll { it.first.get().let { view -> view == null || view === webView } }
        entries += kotlin.native.ref.WeakReference(webView) to content
    }
}
