package dev.nucleusframework.webview.web

import dev.nucleusframework.webview.permission.WebPermissionRequest

/**
 * Desktop [NativeWebView] base.
 *
 * With the Tao backend, the default factory creates:
 *  - [dev.nucleusframework.webview.web.linux.LinuxWebKitNativeWebView] on Linux
 *  - [dev.nucleusframework.webview.web.macos.MacOsWebKitNativeWebView] on macOS
 *  - [dev.nucleusframework.webview.web.windows.WindowsWebView2NativeWebView] on Windows
 */
public actual open class NativeWebView {
    /** The content a [WebView] last loaded here: a backend the app keeps outlives that composition. */
    internal var lastLoadedContent: WebContent? = null

    /**
     * Whether the native engine exists and is not destroyed; until then the other calls do nothing or return their
     * defaults.
     */
    public open fun isReady(): Boolean = false

    /** Why the engine could not be created, or null while it is fine or still coming up. */
    internal open fun creationFailure(): WebViewError? = null

    /**
     * How many navigations the engine finished (loaded or failed), or -1 when the backend does
     * not count them. A load can start and end between two polls of the loading state.
     */
    internal open fun completedNavigations(): Long = -1

    /**
     * Removes and returns the main-frame load failures reported since the last call, each with
     * the [completedNavigations] count it ended (it belongs to the request that count closed).
     */
    internal open fun drainLoadErrors(): List<Pair<Long, WebViewError>> = emptyList()

    /** Whether a page is loading. */
    public open fun isLoading(): Boolean = false

    /** URL of the current page, or null when there is none. */
    public open fun getCurrentUrl(): String? = null

    /** Title of the current page, or null when there is none. */
    public open fun getTitle(): String? = null

    /** Whether the history has an entry before the current page. */
    public open fun canGoBack(): Boolean = false

    /** Whether the history has an entry after the current page. */
    public open fun canGoForward(): Boolean = false

    /** Loads [url], sending [additionalHttpHeaders] with the request. */
    public open fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String> = emptyMap(),
    ): Unit = Unit

    /** Loads [html] as the page content, without a base URL. */
    public open fun loadHtml(html: String): Unit = Unit

    /** Goes to the previous history entry, if any. */
    public open fun goBack(): Unit = Unit

    /** Goes to the next history entry, if any. */
    public open fun goForward(): Unit = Unit

    /** Reloads the current page. */
    public open fun reload(): Unit = Unit

    /** Stops the page load in progress. */
    public open fun stopLoading(): Unit = Unit

    /**
     * Runs [script] in the current page; [callback] receives the result as a string, `""` when the engine is not ready.
     */
    public open fun evaluateJavaScript(
        script: String,
        callback: (String) -> Unit = {},
    ) {
        callback("")
    }

    /** Removes and returns the raw JS bridge messages the page posted since the last call. */
    public open fun drainIpcMessages(): List<String> = emptyList()

    /**
     * Adds [listener], asked with the target URL before each main-frame navigation; the navigation proceeds when
     * every listener returns true (a listener that throws allows it), or when there is none.
     */
    public open fun addNavigateListener(listener: (String) -> Boolean): Unit = Unit

    /** Removes a listener added with [addNavigateListener]. */
    public open fun removeNavigateListener(listener: (String) -> Boolean): Unit = Unit

    /** Sets the handler for web page media permission requests, or null to restore engine defaults. */
    internal open fun setPermissionRequestHandler(handler: ((WebPermissionRequest) -> Unit)?): Unit = Unit

    /** Synchronous screenshot, or null. The built-in engines only capture asynchronously and return null here. */
    public open fun captureScreenshotNative(): ByteArray? = null

    /** Opens the engine's developer tools (WebView2 DevTools, Web Inspector). */
    public open fun openDevTools(): Unit = Unit

    /** Closes the engine's developer tools. */
    public open fun closeDevTools(): Unit = Unit

    /** Gives keyboard focus to the web content. */
    public open fun focus(): Unit = Unit

    /**
     * Releases the native engine, after which every call is a no-op. Called when the [WebView] leaves the composition.
     */
    public open fun destroy(): Unit = Unit
}
