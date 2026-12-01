package dev.nucleusframework.webview.request

import dev.nucleusframework.webview.web.WebViewNavigator

/** Decides whether a main-frame URL request may load. Set it on [WebViewNavigator]. */
public interface RequestInterceptor {
    /**
     * Returns whether to load [request], drop it, or load a modified request instead. Called for
     * [WebViewNavigator.loadUrl] and, depending on the platform, for navigations the page starts itself.
     */
    public fun onInterceptUrlRequest(
        request: WebRequest,
        navigator: WebViewNavigator,
    ): WebRequestInterceptResult
}
