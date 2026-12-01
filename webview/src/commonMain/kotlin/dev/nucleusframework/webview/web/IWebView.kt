package dev.nucleusframework.webview.web

import dev.nucleusframework.webview.jsbridge.WebViewJsBridge
import dev.nucleusframework.webview.jsbridge.jsBridgeObjectScript
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * The platform's WebView: `android.webkit.WebView` on Android, `WKWebView` on iOS, the engine
 * wrapper (WebView2, WKWebView, WebKitGTK) on desktop and the `iframe` holder on wasmJs.
 */
public expect class NativeWebView

/**
 * Platform WebView abstraction.
 */
public interface IWebView {
    public val nativeWebView: NativeWebView

    public val scope: CoroutineScope

    public val webViewJsBridge: WebViewJsBridge?

    /** Whether the history has an entry before the current page. */
    public fun canGoBack(): Boolean

    /** Whether the history has an entry after the current page. */
    public fun canGoForward(): Boolean

    /** Loads [url], sending [additionalHttpHeaders] with the request where the platform supports it. */
    public fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String> = emptyMap(),
    )

    /**
     * Loads [html] as the page content; a null [html] loads nothing. [baseUrl], [mimeType], [encoding]
     * and [historyUrl] are honoured only where the platform supports them (WebView2 has no base URL).
     */
    public suspend fun loadHtml(
        html: String? = null,
        baseUrl: String? = null,
        mimeType: String? = "text/html",
        encoding: String? = "utf-8",
        historyUrl: String? = null,
    )

    /** Loads the HTML file [fileName], located as [readType] describes. */
    public suspend fun loadHtmlFile(
        fileName: String,
        readType: WebViewFileReadType,
    )

    /** Goes to the previous history entry, if any. */
    public fun goBack()

    /** Goes to the next history entry, if any. */
    public fun goForward()

    /** Reloads the current page. */
    public fun reload()

    /** Stops the page load in progress. */
    public fun stopLoading()

    /** Runs [script] in the current page; [callback], when given, receives the result as a string. */
    public fun evaluateJavaScript(
        script: String,
        callback: ((String) -> Unit)? = null,
    )

    /**
     * Captures a screenshot of the WebView.
     * Returns a [ByteArray] containing the image data (typically PNG), or null if failed.
     */
    public suspend fun captureScreenshotOrNull(): ByteArray?

    /**
     * Returns the HTML content of the WebView as a string.
     */
    public suspend fun printToStringOrNull(): String? =
        suspendCancellableCoroutine { continuation ->
            evaluateJavaScript("document.documentElement.outerHTML") { result ->
                continuation.resume(result)
            }
        }

    /** Loads [content] through the matching load function; [WebContent.NavigatorOnly] loads nothing. */
    public suspend fun loadContent(content: WebContent) {
        when (content) {
            is WebContent.Url -> loadUrl(content.url, content.additionalHttpHeaders)
            is WebContent.Data ->
                loadHtml(
                    content.data,
                    content.baseUrl,
                    content.mimeType,
                    content.encoding,
                    content.historyUrl,
                )

            is WebContent.File -> loadHtmlFile(content.fileName, content.readType)
            WebContent.NavigatorOnly -> Unit
        }
    }

    /**
     * Installs the JS object of [webViewJsBridge] in the current page, or does nothing without a bridge.
     * Called after each page load.
     */
    public fun injectJsBridge() {
        val bridge = webViewJsBridge ?: return
        // Transport is attached by the platform override right after this call.
        evaluateJavaScript(
            jsBridgeObjectScript(bridge.jsBridgeName, "/* platform override */"),
        )
    }

    /** Connects the platform's message channel to [webViewJsBridge]; called once, by [initWebView]. */
    public fun initJsBridge(webViewJsBridge: WebViewJsBridge)

    /** Prepares a newly created WebView; the default initialises the JS bridge, if any. */
    public fun initWebView() {
        webViewJsBridge?.let { initJsBridge(it) }
    }
}
