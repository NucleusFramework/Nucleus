package dev.nucleusframework.webview.jsbridge

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import dev.nucleusframework.webview.util.KLogger
import dev.nucleusframework.webview.web.IWebView
import dev.nucleusframework.webview.web.WebViewNavigator
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Routes the messages a page posts through its `window.<jsBridgeName>` object to the registered
 * [IJsMessageHandler]s and sends their replies back. Pass it to [dev.nucleusframework.webview.web.WebView],
 * which installs that object in every page.
 */
@Immutable
public open class WebViewJsBridge(
    public val navigator: WebViewNavigator? = null,
    public val jsBridgeName: String = "kmpJsBridge",
) {
    private val dispatcher = JsMessageDispatcher()

    public var webView: IWebView? = null

    /** Registers [handler] under its [IJsMessageHandler.methodName], replacing any handler of that name. */
    public fun register(handler: IJsMessageHandler): Unit = dispatcher.registerJSHandler(handler)

    /** Removes the handler registered under [handler]'s method name. */
    public fun unregister(handler: IJsMessageHandler): Unit = dispatcher.unregisterJSHandler(handler)

    /** Removes every handler. Called when the WebView using this bridge leaves the composition. */
    public fun clear(): Unit = dispatcher.clear()

    /**
     * Hands [message] to its handler. A handler that throws is logged and the call dropped:
     * the exception used to escape into the composition that drains the messages and take the
     * whole application down.
     */
    public fun dispatch(message: JsMessage) {
        runCatching {
            dispatcher.dispatch(
                message,
                navigator,
            ) { payload ->
                onCallback(payload, message.callbackId)
            }
        }.onFailure {
            KLogger.e(it, tag = "WebViewJsBridge") { "handler '${message.methodName}' threw" }
        }
    }

    private fun onCallback(
        data: String,
        callbackId: Int,
    ) {
        if (callbackId < 0) return
        val encoded = Json.encodeToString(data)
        val script = "window.$jsBridgeName.onCallback($callbackId, $encoded);"
        KLogger.d(tag = "WebViewJsBridge") { "onCallback id=$callbackId bytes=${data.length}" }
        webView?.evaluateJavaScript(script)
    }
}

/**
 * Remembers a [WebViewJsBridge] named `kmpJsBridge`. [navigator] is handed to the handlers; only the
 * value of the first composition is kept.
 */
@Composable
public fun rememberWebViewJsBridge(navigator: WebViewNavigator? = null): WebViewJsBridge =
    remember { WebViewJsBridge(navigator) }
