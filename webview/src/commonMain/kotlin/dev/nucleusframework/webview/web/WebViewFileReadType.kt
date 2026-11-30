package dev.nucleusframework.webview.web

/** How [WebContent.File] and [IWebView.loadHtmlFile] locate their file name. */
public enum class WebViewFileReadType {
    /**
     * A path among the app's bundled resources, also looked up under the `files` and `assets`
     * folders of `composeResources` / `compose-resources`.
     */
    ASSET_RESOURCES,

    /** A URI loaded as is, such as the one Compose Resources' `Res.getUri` returns. */
    COMPOSE_RESOURCE_FILES,
}
