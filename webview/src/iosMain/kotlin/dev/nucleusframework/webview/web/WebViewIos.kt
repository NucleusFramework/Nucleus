package dev.nucleusframework.webview.web

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitInteropInteractionMode
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import dev.nucleusframework.webview.jsbridge.WebViewJsBridge
import dev.nucleusframework.webview.setting.WebSettings
import dev.nucleusframework.webview.util.toUIColor
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cValue
import kotlinx.cinterop.readValue
import platform.CoreGraphics.CGRectZero
import platform.Foundation.NSOperatingSystemVersion
import platform.Foundation.NSProcessInfo
import platform.Foundation.setValue
import platform.WebKit.WKAudiovisualMediaTypeAll
import platform.WebKit.WKAudiovisualMediaTypeNone
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.javaScriptEnabled

/**
 * iOS WebView implementation: the `WKWebView` made by [factory] in a `UIKitView`.
 *
 * The composable never destroys the `WKWebView` (ARC frees it once nothing holds it). One the app
 * keeps, handed back by its factory to a later composition (a screen navigated back to, #1033), is
 * shown again with its page intact: a new [state] is synced from that page, and content equal to
 * what it last loaded is not loaded again.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalComposeUiApi::class)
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
    val observer = remember { WKWebViewObserver(state, navigator) }
    val navigationDelegate = remember { WKNavigationDelegate(state, navigator) }
    val scope = rememberCoroutineScope()

    Box(modifier) {
        UIKitView(
            factory = {
                val config =
                    WKWebViewConfiguration().apply {
                        defaultWebpagePreferences.allowsContentJavaScript = state.webSettings.isJavaScriptEnabled
                        preferences.apply {
                            setValue(
                                state.webSettings.allowFileAccessFromFileURLs,
                                forKey = "allowFileAccessFromFileURLs",
                            )
                            javaScriptEnabled = state.webSettings.isJavaScriptEnabled
                        }
                        setValue(
                            value = state.webSettings.allowUniversalAccessFromFileURLs,
                            forKey = "allowUniversalAccessFromFileURLs",
                        )
                        state.webSettings.iOSWebSettings.let {
                            allowsInlineMediaPlayback = it.allowsInlineMediaPlayback
                            mediaTypesRequiringUserActionForPlayback =
                                if (it.mediaPlaybackRequiresUserAction) {
                                    WKAudiovisualMediaTypeAll
                                } else {
                                    WKAudiovisualMediaTypeNone
                                }
                        }
                    }

                factory(WebViewFactoryParam(config))
                    .apply {
                        onCreated(this)

                        customUserAgent = state.webSettings.customUserAgentString

                        addProgressObservers(observer)
                        this.navigationDelegate = navigationDelegate

                        applyIOSSettings(this, state.webSettings)
                    }.also { wkWebView ->
                        syncFromLoadedPage(wkWebView, state, navigator)
                        val iosWebView = IOSWebView(wkWebView, scope, webViewJsBridge)
                        state.webView = iosWebView
                        webViewJsBridge?.webView = iosWebView
                    }
            },
            modifier = Modifier.fillMaxSize(),
            update = { wkWebView ->
                wkWebView.customUserAgent = state.webSettings.customUserAgentString

                wkWebView.configuration.defaultWebpagePreferences.allowsContentJavaScript =
                    state.webSettings.isJavaScriptEnabled
                wkWebView.configuration.preferences.apply {
                    setValue(
                        state.webSettings.allowFileAccessFromFileURLs,
                        forKey = "allowFileAccessFromFileURLs",
                    )
                    javaScriptEnabled = state.webSettings.isJavaScriptEnabled
                }
                wkWebView.configuration.setValue(
                    value = state.webSettings.allowUniversalAccessFromFileURLs,
                    forKey = "allowUniversalAccessFromFileURLs",
                )

                applyIOSSettings(wkWebView, state.webSettings)
            },
            onRelease = { wkWebView ->
                state.webView = null
                webViewJsBridge?.webView = null

                wkWebView.removeProgressObservers(observer)
                wkWebView.configuration.userContentController.removeScriptMessageHandlerForName(
                    IOS_JS_BRIDGE_HANDLER_NAME,
                )
                wkWebView.navigationDelegate = null

                onDispose(wkWebView)
            },
            properties =
                UIKitInteropProperties(
                    interactionMode = UIKitInteropInteractionMode.NonCooperative,
                    isNativeAccessibilityEnabled = true,
                ),
        )
        content()
    }
}

/** The [config] a factory creates its `WKWebView` with. */
public actual data class WebViewFactoryParam(
    public val config: WKWebViewConfiguration,
)

/** Creates a `WKWebView` with [WebViewFactoryParam.config]. */
@OptIn(ExperimentalForeignApi::class)
public actual fun defaultWebViewFactory(param: WebViewFactoryParam): NativeWebView =
    WKWebView(
        frame = CGRectZero.readValue(),
        configuration = param.config,
    )

@OptIn(ExperimentalForeignApi::class)
private fun applyIOSSettings(
    webView: WKWebView,
    settings: WebSettings,
) {
    val iOSSettings = settings.iOSWebSettings
    val backgroundColor = (iOSSettings.backgroundColor ?: settings.backgroundColor).toUIColor()

    webView.setOpaque(iOSSettings.opaque)
    if (!iOSSettings.opaque) {
        webView.setBackgroundColor(backgroundColor)
        webView.scrollView.setBackgroundColor(backgroundColor)
    }
    webView.scrollView.pinchGestureRecognizer?.enabled = settings.supportZoom

    val minSetInspectableVersion =
        cValue<NSOperatingSystemVersion> {
            majorVersion = 16
            minorVersion = 4
            patchVersion = 0
        }
    if (NSProcessInfo.processInfo.isOperatingSystemAtLeastVersion(minSetInspectableVersion)) {
        webView.setInspectable(iOSSettings.isInspectable)
    }
}

/**
 * A kept `WKWebView` comes back with a page already loaded, whose events were reported to the
 * previous composition: a new [state] would otherwise stay Initializing with no URL or title.
 */
private fun syncFromLoadedPage(
    webView: WKWebView,
    state: WebViewState,
    navigator: WebViewNavigator,
) {
    val url = webView.URL?.absoluteString ?: return
    state.lastLoadedUrl = url
    state.pageTitle = webView.title
    state.loadingState =
        if (webView.loading) LoadingState.Loading(webView.estimatedProgress.toFloat()) else LoadingState.Finished
    navigator.canGoBack = webView.canGoBack
    navigator.canGoForward = webView.canGoForward
}
