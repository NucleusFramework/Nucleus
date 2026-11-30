package dev.nucleusframework.webview.request

/** A URL request seen by a [RequestInterceptor]; [headers] are the extra HTTP headers sent with it. */
public data class WebRequest(
    val url: String,
    val headers: MutableMap<String, String> = mutableMapOf(),
    val isForMainFrame: Boolean = false,
    val isRedirect: Boolean = false,
    val method: String = "GET",
)
