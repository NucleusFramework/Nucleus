package dev.nucleusframework.webview.jsbridge

import dev.nucleusframework.webview.web.WebViewNavigator
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Interface for handling JS messages.
 */
public interface IJsMessageHandler {
    /** Name of the JS method this handler answers, the key [WebViewJsBridge] registers it under. */
    public fun methodName(): String

    /** Whether this handler answers [methodName]. [WebViewJsBridge] routes on [methodName] alone and never calls it. */
    public fun canHandle(methodName: String): Boolean = methodName() == methodName

    /**
     * Handles [message], on the UI thread. [callback] sends its argument to the JS callback the page
     * passed with the call, and does nothing when there is none.
     */
    public fun handle(
        message: JsMessage,
        navigator: WebViewNavigator?,
        callback: (String) -> Unit,
    )
}

/**
 * Decode the params of [JsMessage] to the given type.
 *
 * Note: requires callers to provide serializers (e.g., `@Serializable`) for their own types.
 */
public inline fun <reified T : Any> IJsMessageHandler.processParams(message: JsMessage): T =
    Json.decodeFromString(message.params)

/**
 * Encode the given data to a JSON string.
 */
public inline fun <reified T : Any> IJsMessageHandler.dataToJsonString(res: T): String = Json.encodeToString(res)
