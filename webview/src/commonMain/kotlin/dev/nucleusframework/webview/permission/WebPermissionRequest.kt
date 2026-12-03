package dev.nucleusframework.webview.permission

/**
 * A permission request raised by a web page (for example `navigator.mediaDevices.getUserMedia`).
 *
 * Answer it with [grant] or [deny], either synchronously inside
 * [dev.nucleusframework.webview.web.WebViewState.onPermissionRequest] or asynchronously (for
 * example after showing a confirmation dialog). Only the first call to [grant] or [deny] takes
 * effect; subsequent calls are ignored. Any request still unanswered when the WebView is disposed
 * is denied automatically.
 */
public interface WebPermissionRequest {
    /**
     * Security origin of the requesting page (for example `https://example.com`), or an empty
     * string when the engine does not report one.
     */
    public val origin: String

    /** The resources the page asked access to. */
    public val resources: Set<WebPermissionResource>

    /** Grants access to [resources]. Safe to call from any thread. */
    public fun grant()

    /** Denies access to [resources]. Safe to call from any thread. */
    public fun deny()
}
