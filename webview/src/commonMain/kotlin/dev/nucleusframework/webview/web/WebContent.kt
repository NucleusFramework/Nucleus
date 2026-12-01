package dev.nucleusframework.webview.web

/** What a [WebViewState] shows; assigning [WebViewState.content] loads the new content. */
public sealed class WebContent {
    /** A URL, loaded with [additionalHttpHeaders]. */
    public data class Url(
        val url: String,
        val additionalHttpHeaders: Map<String, String> = emptyMap(),
    ) : WebContent()

    /** In-memory HTML (or another [mimeType]), with [baseUrl] resolving its relative URLs. */
    public data class Data(
        val data: String,
        val baseUrl: String? = null,
        val encoding: String = "utf-8",
        val mimeType: String? = null,
        val historyUrl: String? = null,
    ) : WebContent()

    /** An HTML file shipped with the app, located as [readType] describes. */
    public data class File(
        val fileName: String,
        val readType: WebViewFileReadType,
    ) : WebContent()

    /** The state loads nothing: the page is driven by [WebViewNavigator] alone. */
    public data object NavigatorOnly : WebContent()
}
