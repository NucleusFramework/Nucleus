package dev.nucleusframework.webview.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import dev.nucleusframework.webview.jsbridge.WebViewJsBridge
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.merge

/**
 * Factory of the platform WebView a [WebView] shows, instead of [defaultWebViewFactory]. A WebView
 * it returns belongs to the app: it is shown like any other but not destroyed when the composable
 * leaves, so the factory can hand the same one back later (a screen navigated back to) with its
 * page intact. The app destroys it once it drops it. Not on the web, where the browser reloads an
 * iframe that leaves the page: the factory gets the iframe to wrap in
 * `WebViewFactoryParam.existingElement`.
 */
public val LocalWebViewFactory: ProvidableCompositionLocal<((WebViewFactoryParam) -> NativeWebView)?> =
    staticCompositionLocalOf<
        (
            (WebViewFactoryParam) -> NativeWebView
        )?,
    > { null }

/**
 * Multiplatform WebView composable.
 *
 * @param content Compose UI drawn **over** the embedded native WebView
 * (same role as [dev.nucleusframework.window.tao.NativeView]'s content slot).
 * On desktop this is required for overlays above the native surface; on
 * Android / iOS / Wasm it is a regular Compose sibling layered on top.
 */
@Composable
public fun WebView(
    state: WebViewState,
    modifier: Modifier = Modifier,
    navigator: WebViewNavigator = rememberWebViewNavigator(),
    webViewJsBridge: WebViewJsBridge? = null,
    onCreated: (NativeWebView) -> Unit = {},
    onDispose: (NativeWebView) -> Unit = {},
    content: @Composable () -> Unit = {},
) {
    val factory = LocalWebViewFactory.current ?: ::defaultWebViewFactory

    val webView = state.webView

    webView?.let { wv ->
        LaunchedEffect(wv, navigator) {
            with(navigator) {
                wv.handleNavigationEvents()
            }
        }

        LaunchedEffect(wv, state) {
            snapshotFlow { state.content }.collect { pageContent ->
                wv.loadContent(pageContent)
            }
        }

        if (webViewJsBridge != null) {
            LaunchedEffect(wv, state) {
                val loadingStateFlow =
                    snapshotFlow { state.loadingState }.filterIsInstance<LoadingState.Finished>()
                val lastLoadedUrlFlow =
                    snapshotFlow { state.lastLoadedUrl }.filter { !it.isNullOrEmpty() }

                // Inject on Finished *or* URL change. Gating only on Finished misses
                // navigations that never leave Finished in the Compose poller
                // (e.g. very fast data: loads on WebView2).
                merge(loadingStateFlow, lastLoadedUrlFlow).collect {
                    wv.injectJsBridge()
                }
            }
        }
    }

    ActualWebView(
        state = state,
        modifier = modifier,
        navigator = navigator,
        webViewJsBridge = webViewJsBridge,
        onCreated = onCreated,
        onDispose = onDispose,
        factory = factory,
        content = content,
    )

    DisposableEffect(Unit) {
        onDispose { webViewJsBridge?.clear() }
    }
}

/** What a WebView factory gets to create the platform's [NativeWebView]. */
public expect class WebViewFactoryParam

/** Creates the platform's default [NativeWebView]. */
public expect fun defaultWebViewFactory(param: WebViewFactoryParam): NativeWebView

/**
 * Whether [factory] is [defaultWebViewFactory], whose WebViews this module creates and destroys. A
 * WebView from any other factory belongs to the app (#1000, #1033): it is left alive when its
 * composable leaves, for the factory to hand it back later.
 */
internal fun isDefaultWebViewFactory(factory: (WebViewFactoryParam) -> NativeWebView): Boolean =
    factory == ::defaultWebViewFactory

/**
 * Platform host of the native WebView, created through [factory], with [content] drawn over it.
 * Use [WebView], which also drives navigation, content loading and the JS bridge.
 */
@Composable
public expect fun ActualWebView(
    state: WebViewState,
    modifier: Modifier = Modifier,
    navigator: WebViewNavigator = rememberWebViewNavigator(),
    webViewJsBridge: WebViewJsBridge? = null,
    onCreated: (NativeWebView) -> Unit = {},
    onDispose: (NativeWebView) -> Unit = {},
    factory: (WebViewFactoryParam) -> NativeWebView = ::defaultWebViewFactory,
    content: @Composable () -> Unit = {},
)
