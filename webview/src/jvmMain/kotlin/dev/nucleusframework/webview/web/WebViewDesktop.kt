package dev.nucleusframework.webview.web

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.webview.cookie.DesktopCookieManager
import dev.nucleusframework.webview.jsbridge.WebViewJsBridge
import dev.nucleusframework.webview.jsbridge.jsBridgeObjectScript
import dev.nucleusframework.webview.jsbridge.parseJsMessage
import dev.nucleusframework.webview.request.WebRequest
import dev.nucleusframework.webview.request.WebRequestInterceptResult
import dev.nucleusframework.webview.util.KLogger
import dev.nucleusframework.webview.web.linux.LinuxWebKitNativeWebView
import dev.nucleusframework.webview.web.linux.WebKitLinuxBridge
import dev.nucleusframework.webview.web.macos.MacOsWebKitNativeWebView
import dev.nucleusframework.webview.web.macos.WebKitMacOsBridge
import dev.nucleusframework.webview.web.windows.WebView2WindowsBridge
import dev.nucleusframework.webview.web.windows.WindowsWebView2NativeWebView
import dev.nucleusframework.window.tao.LocalTaoWindow
import dev.nucleusframework.window.tao.NativeView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * Inputs of the desktop factory: the [state] to show, the Windows parent window and the name of the JS
 * bridge object to install at document start.
 */
public actual class WebViewFactoryParam(
    public val state: WebViewState,
    public val fileContent: String = "",
    /** Windows only: parent Tao HWND. Required to create a real WebView2. */
    public val parentHwnd: Long = 0L,
    /**
     * Name of the JS bridge object to install at document start, or null when
     * the WebView is used without a [WebViewJsBridge].
     */
    public val jsBridgeName: String? = null,
)

/**
 * JS bridge bootstrap injected natively at document start.
 *
 * Desktop [LoadingState] is derived from a poller, so post-load injection can
 * miss a navigation that starts and finishes inside one tick (in-memory HTML,
 * `data:` URLs, cached pages) or that keeps the same URL. Installing the
 * object as a native user script makes it available to page scripts from the
 * first statement of every document, on every backend.
 */
private fun desktopJsBridgeScript(jsBridgeName: String?): String? {
    val name = jsBridgeName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return jsBridgeObjectScript(
        name = name,
        postMessageBody = "if (window.ipc && window.ipc.postMessage) window.ipc.postMessage(message);",
    )
}

/**
 * Default factory: real WebKit2GTK on Linux, WKWebView on macOS, WebView2 on
 * Windows when the native lib loads (and Windows parent HWND is available).
 */
public actual fun defaultWebViewFactory(param: WebViewFactoryParam): NativeWebView {
    val settings = param.state.webSettings
    val desktop = settings.desktopWebSettings
    val bridgeScript = desktopJsBridgeScript(param.jsBridgeName)
    val background =
        if (desktop.transparent) {
            settings.backgroundColor
        } else {
            val c = settings.backgroundColor
            if (c.alpha < 1f) androidx.compose.ui.graphics.Color.White else c.copy(alpha = 1f)
        }

    if (Platform.Current == Platform.Linux && WebKitLinuxBridge.isLoaded) {
        val view =
            LinuxWebKitNativeWebView(
                customUserAgent = settings.customUserAgentString,
                dataDirectory = desktop.dataDirectory,
                initScript = desktop.initScript,
                jsBridgeScript = bridgeScript,
                incognito = desktop.incognito,
                enableDevtools = desktop.enableDevtools,
                javascriptEnabled = settings.isJavaScriptEnabled,
                zoomLevel = settings.zoomLevel,
                transparent = desktop.transparent,
                backgroundColor = background,
            )
        if (view.isCreated) return view
        KLogger.e(tag = "WebView") { "WebKitGTK could not be created; the WebView stays empty" }
    }

    if (Platform.Current == Platform.MacOS && WebKitMacOsBridge.isLoaded) {
        val view =
            MacOsWebKitNativeWebView(
                customUserAgent = settings.customUserAgentString,
                dataDirectory = desktop.dataDirectory,
                initScript = desktop.initScript,
                jsBridgeScript = bridgeScript,
                incognito = desktop.incognito,
                enableDevtools = desktop.enableDevtools,
                javascriptEnabled = settings.isJavaScriptEnabled,
                zoomLevel = settings.zoomLevel,
                transparent = desktop.transparent,
                backgroundColor = background,
            )
        if (view.isCreated) return view
        KLogger.e(tag = "WebView") { "WKWebView could not be created; the WebView stays empty" }
    }

    if (
        Platform.Current == Platform.Windows &&
        WebView2WindowsBridge.isLoaded &&
        param.parentHwnd != 0L
    ) {
        val view =
            WindowsWebView2NativeWebView(
                parentHwnd = param.parentHwnd,
                customUserAgent = settings.customUserAgentString,
                dataDirectory = desktop.dataDirectory,
                initScript = desktop.initScript,
                jsBridgeScript = bridgeScript,
                incognito = desktop.incognito,
                enableDevtools = desktop.enableDevtools,
                javascriptEnabled = settings.isJavaScriptEnabled,
                zoomLevel = settings.zoomLevel,
                transparent = desktop.transparent,
                backgroundColor = background,
            )
        // A WebView that cannot be made degrades to an empty one: throwing here, inside
        // composition, used to take the whole application down.
        if (view.isCreated) return view
        KLogger.e(tag = "WebView") { "WebView2 is unavailable in this window; the WebView stays empty" }
    }

    return NativeWebView()
}

private fun NativeWebView.isLiveBackend(): Boolean =
    this is LinuxWebKitNativeWebView ||
        this is MacOsWebKitNativeWebView ||
        this is WindowsWebView2NativeWebView

/**
 * Desktop WebView composable.
 *
 * **Linux + Tao**: embeds a real WebKit2GTK view via [NativeView].
 * **macOS + Tao**: embeds a real WKWebView via [NativeView].
 * **Windows + Tao**: embeds a real WebView2 view via [NativeView] (DComp).
 *
 * Outside a Tao [dev.nucleusframework.application.DecoratedWindow],
 * [NativeView] falls back to an empty box — the WebView only works with
 * the Tao backend.
 *
 * A backend made by [defaultWebViewFactory] is destroyed when this composable leaves. One handed
 * out by any other [factory] (or [LocalWebViewFactory]) belongs to the app (#1033): it leaves the
 * window but stays alive, so the factory can return it to a later composition (a screen navigated
 * back to) with its page and history intact; content equal to what it last loaded is not loaded
 * again. Such a backend must come back in the window it was created for (WebView2 is bound to it),
 * and be shown by one WebView at a time. The app destroys it once it drops it.
 */
@Composable
public actual fun ActualWebView(
    state: WebViewState,
    modifier: Modifier,
    navigator: WebViewNavigator,
    webViewJsBridge: WebViewJsBridge?,
    onCreated: (NativeWebView) -> Unit,
    onDispose: (NativeWebView) -> Unit,
    factory: (WebViewFactoryParam) -> NativeWebView,
    content: @Composable () -> Unit,
) {
    val currentOnDispose by rememberUpdatedState(onDispose)
    val scope = rememberCoroutineScope()

    val parentHwnd =
        if (Platform.Current == Platform.Windows) {
            LocalTaoWindow.current?.nativeHandle ?: 0L
        } else {
            0L
        }

    val ownsWebView = isDefaultWebViewFactory(factory)

    // Keyed by name (not identity) so a remembered bridge never recreates the
    // WebView, while a late-arriving bridge still gets its document-start script.
    val jsBridgeName = webViewJsBridge?.jsBridgeName

    // Each composition owns the backend it created. Reusing the live one found in
    // `state.webView` handed a recreated composition (a moved or re-keyed WebView) a backend
    // the previous composition's onDispose destroyed right after: a dead, blank WebView.
    val nativeWebView =
        remember(state, factory, parentHwnd, jsBridgeName) {
            factory(
                WebViewFactoryParam(
                    state,
                    parentHwnd = parentHwnd,
                    jsBridgeName = jsBridgeName,
                ),
            )
        }

    val desktopWebView =
        remember(nativeWebView, scope, webViewJsBridge) {
            DesktopWebView(
                nativeWebView = nativeWebView,
                scope = scope,
                webViewJsBridge = webViewJsBridge,
            )
        }

    LaunchedEffect(desktopWebView) {
        state.webView = desktopWebView
        webViewJsBridge?.webView = desktopWebView
        (state.cookieManager as? DesktopCookieManager)?.attach(nativeWebView)
        if (nativeWebView.isLiveBackend()) {
            // The state outlives its backend: a new one (the WebView moved or was recreated)
            // starts from nothing, not from the Finished the previous one left, which reported
            // a page that did not exist yet.
            state.loadingState = LoadingState.Initializing
        } else {
            // No-op backend: mark finished so demos don't spin forever.
            state.loadingState = LoadingState.Finished
            navigator.canGoBack = false
            navigator.canGoForward = false
        }
    }

    // Poll native state (URL / loading / title / nav) and drain IPC.
    LaunchedEffect(nativeWebView, state, navigator) {
        if (!nativeWebView.isLiveBackend()) return@LaunchedEffect
        var lastCompleted = nativeWebView.completedNavigations()
        while (true) {
            if (!nativeWebView.isReady()) {
                val failure = nativeWebView.creationFailure()
                if (failure != null) {
                    // The engine never came up: say so once and stop polling, instead of
                    // showing Initializing forever.
                    state.errorsForCurrentRequest.add(failure)
                    state.loadingState = LoadingState.Finished
                    return@LaunchedEffect
                }
                if (state.loadingState !is LoadingState.Initializing) {
                    state.loadingState = LoadingState.Initializing
                }
                delay(50.milliseconds)
                continue
            }

            val isLoading = nativeWebView.isLoading()
            val url = nativeWebView.getCurrentUrl()
            val title = nativeWebView.getTitle()
            val completed = nativeWebView.completedNavigations()

            // errorsForCurrentRequest holds the failures of the latest request only: cleared when
            // one starts, or when one ended unseen between two polls; then the failures of the
            // last navigation that ended are added (ComposeNativeWebview#69).
            if ((isLoading && state.loadingState !is LoadingState.Loading) || completed > lastCompleted) {
                state.errorsForCurrentRequest.clear()
            }
            nativeWebView
                .drainLoadErrors()
                .filter { (navigation, _) -> navigation == completed }
                .forEach { (_, error) -> state.errorsForCurrentRequest.add(error) }
            lastCompleted = completed

            // Do NOT treat a freshly created idle WebView as Finished — isLoading
            // is false before any navigation, which would race loadHtml drivers.
            state.loadingState =
                if (isLoading) {
                    val next =
                        when (val current = state.loadingState) {
                            is LoadingState.Loading -> (current.progress + 0.02f).coerceAtMost(0.9f)
                            else -> 0.1f
                        }
                    LoadingState.Loading(next)
                } else {
                    when (state.loadingState) {
                        is LoadingState.Loading -> LoadingState.Finished
                        is LoadingState.Finished -> LoadingState.Finished
                        is LoadingState.Initializing -> {
                            // A page loaded between two polls (loadHtml of a small page: no
                            // title, still about:blank) never showed as loading.
                            val hasDocument =
                                (!url.isNullOrBlank() && url != "about:blank") ||
                                    !title.isNullOrBlank() ||
                                    nativeWebView.completedNavigations() > 0
                            if (hasDocument) LoadingState.Finished else LoadingState.Initializing
                        }
                    }
                }

            // Always publish the latest source — do not gate on isLoading.
            // (A stuck isLoading flag must not leave lastLoadedUrl blank.)
            if (!url.isNullOrBlank()) {
                state.lastLoadedUrl = url
            }

            if (!title.isNullOrBlank()) {
                state.pageTitle = title
            }

            // No "document-ready" shortcut here: the URL is known from the moment a navigation
            // starts, so treating "loading with a URL" as Finished reported pages that did not
            // exist yet (bridge injected and page scripts called too early). A backend whose
            // isLoading can stick must be fixed in the backend.

            navigator.canGoBack = nativeWebView.canGoBack()
            navigator.canGoForward = nativeWebView.canGoForward()

            delay(120.milliseconds)
        }
    }

    LaunchedEffect(nativeWebView, webViewJsBridge) {
        if (!nativeWebView.isLiveBackend() || webViewJsBridge == null) {
            return@LaunchedEffect
        }
        while (true) {
            for (raw in nativeWebView.drainIpcMessages()) {
                parseJsMessage(raw)?.let { webViewJsBridge.dispatch(it) }
            }
            delay(50.milliseconds)
        }
    }

    DisposableEffect(nativeWebView, navigator) {
        val listener: (String) -> Boolean = a@{
            if (navigator.requestInterceptor == null) {
                return@a true
            }
            val webRequest =
                WebRequest(
                    url = it,
                    headers = mutableMapOf(),
                    isForMainFrame = true,
                    isRedirect = true,
                )
            return@a when (
                val interceptResult =
                    navigator.requestInterceptor.onInterceptUrlRequest(webRequest, navigator)
            ) {
                WebRequestInterceptResult.Allow -> true
                WebRequestInterceptResult.Reject -> false
                is WebRequestInterceptResult.Modify -> {
                    interceptResult.request.let { modified ->
                        navigator.stopLoading()
                        navigator.loadUrl(modified.url, modified.headers)
                    }
                    false
                }
            }
        }
        nativeWebView.addNavigateListener(listener)
        onDispose {
            nativeWebView.removeNavigateListener(listener)
        }
    }

    DisposableEffect(nativeWebView, state) {
        nativeWebView.setPermissionRequestHandler { request ->
            val handler = state.onPermissionRequest
            if (handler != null) {
                handler(request)
            } else {
                request.deny()
            }
        }
        onDispose {
            nativeWebView.setPermissionRequestHandler(null)
        }
    }

    // NativeView keeps the platform view its factory made first: a new backend for the same
    // call site needs a new NativeView, or it never gets its bounds.
    key(nativeWebView) {
        PlatformWebView(nativeWebView, keepAlive = !ownsWebView, modifier, onCreated, content)
    }

    DisposableEffect(nativeWebView) {
        onDispose {
            // Only what is still ours: a composition that replaced this one may already have
            // published its own WebView.
            if (state.webView?.nativeWebView === nativeWebView) state.webView = null
            if (webViewJsBridge?.webView?.nativeWebView === nativeWebView) webViewJsBridge.webView = null
            (state.cookieManager as? DesktopCookieManager)?.detach(nativeWebView)
            currentOnDispose(nativeWebView)
            // Kept by the app: alive for the composition that takes it next (NativeView took it
            // out of the window).
            if (ownsWebView) nativeWebView.destroy()
        }
    }
}

@Composable
private fun PlatformWebView(
    nativeWebView: NativeWebView,
    keepAlive: Boolean,
    modifier: Modifier,
    onCreated: (NativeWebView) -> Unit,
    content: @Composable () -> Unit,
) {
    val linuxWebView = nativeWebView as? LinuxWebKitNativeWebView
    val macosWebView = nativeWebView as? MacOsWebKitNativeWebView
    val windowsWebView = nativeWebView as? WindowsWebView2NativeWebView
    when {
        linuxWebView != null -> {
            NativeView(
                factory = { linuxWebView.asPlatformView() },
                modifier = modifier,
                update = { },
                content = content,
            )
            LaunchedEffect(nativeWebView) {
                onCreated(nativeWebView)
            }
        }
        macosWebView != null -> {
            NativeView(
                factory = { macosWebView.asPlatformView() },
                modifier = modifier,
                update = { },
                content = content,
            )
            LaunchedEffect(nativeWebView) {
                onCreated(nativeWebView)
            }
        }
        windowsWebView != null -> {
            NativeView(
                factory = { windowsWebView.asPlatformView(keepAlive) },
                modifier = modifier,
                update = { },
                content = content,
            )
            LaunchedEffect(nativeWebView) {
                onCreated(nativeWebView)
            }
        }
        else -> {
            // Unsupported platform or no engine (no-op backend): empty layout slot + overlay.
            Box(modifier) {
                LaunchedEffect(nativeWebView) {
                    onCreated(nativeWebView)
                }
                content()
            }
        }
    }
}

/**
 * Captures the WebView and decodes it into an [ImageBitmap], or returns null when the
 * capture failed. Decoding goes through Skia, never AWT.
 */
public suspend fun IWebView.captureImageBitmapOrNull(): ImageBitmap? {
    val bytes = captureScreenshotOrNull() ?: return null
    return withContext(Dispatchers.Default) {
        runCatching {
            org.jetbrains.skia.Image
                .makeFromEncoded(bytes)
                .toComposeImageBitmap()
        }.getOrNull()
    }
}
