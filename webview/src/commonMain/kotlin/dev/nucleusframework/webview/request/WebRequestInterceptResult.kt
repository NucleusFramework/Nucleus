package dev.nucleusframework.webview.request

/** Outcome of [RequestInterceptor.onInterceptUrlRequest]. */
public sealed interface WebRequestInterceptResult {
    /** Load the request as is. */
    public data object Allow : WebRequestInterceptResult

    /** Drop the request. */
    public data object Reject : WebRequestInterceptResult

    /** Load [request] instead of the intercepted one. */
    public class Modify(
        public val request: WebRequest,
    ) : WebRequestInterceptResult
}
