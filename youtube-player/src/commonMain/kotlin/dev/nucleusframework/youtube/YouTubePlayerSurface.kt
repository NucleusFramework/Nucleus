package dev.nucleusframework.youtube

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import dev.nucleusframework.webview.jsbridge.IJsMessageHandler
import dev.nucleusframework.webview.jsbridge.JsMessage
import dev.nucleusframework.webview.jsbridge.rememberWebViewJsBridge
import dev.nucleusframework.webview.request.RequestInterceptor
import dev.nucleusframework.webview.request.WebRequest
import dev.nucleusframework.webview.request.WebRequestInterceptResult
import dev.nucleusframework.webview.web.WebView
import dev.nucleusframework.webview.web.WebViewNavigator
import dev.nucleusframework.webview.web.rememberWebViewNavigator
import dev.nucleusframework.webview.web.rememberWebViewStateWithHTMLData

/**
 * Shows the video of [state] without YouTube's playback controls: the app draws its own in
 * [overlay] and drives [state]. The counterpart of `VideoPlayerSurface` for YouTube videos, which
 * only YouTube's own player may play: here the official IFrame Player API (`controls=0`) in a
 * WebView (WebView2, WKWebView, WebKitGTK, Android WebView, an iframe on the web).
 *
 * What stays is what YouTube's policies require the player to show: the video's title and
 * channel, the YouTube logo, and their links (they open in the system browser). The page is black
 * until the player is up.
 *
 * YouTube's rules for an app embedding its player, which this surface leaves to the app:
 * - [overlay] may hold playback controls (play, pause, seek, mute, fullscreen) and a play button
 *   over the thumbnail, never anything that covers the title, the logo or other player UI;
 * - a video may start on its own (`autoplay`) only once more than half of the surface is on
 *   screen, and one surface at a time;
 * - the surface is at least 200 × 200 dp.
 *
 * The surface fills [modifier]'s bounds and letterboxes the video in black: give it the video's
 * shape, usually `Modifier.aspectRatio(16f / 9f)`. Input [overlay] does not consume reaches the
 * player.
 *
 * @param state What plays and the controls that drive it. One surface per state at a time.
 * @param modifier Size and placement of the surface.
 * @param options Player setup; a change reloads the player (the video resumes where it was).
 * @param overlay Compose content drawn over the video (controls, title, a loading indicator).
 */
@Composable
public fun YouTubePlayerSurface(
    state: YouTubePlayerState,
    modifier: Modifier = Modifier,
    options: YouTubePlayerOptions = remember { YouTubePlayerOptions() },
    overlay: @Composable () -> Unit = {},
) {
    val origin = options.origin?.trimEnd('/') ?: originOf(defaultAppIdentifier())
    val html = remember(options) { youTubePlayerHtml(options) }
    val webViewState = rememberWebViewStateWithHTMLData(data = html, baseUrl = "$origin/")
    remember(webViewState) {
        // Read when the platform WebView is created, which comes after this composition.
        webViewState.webSettings.apply {
            backgroundColor = Color.Black
            supportZoom = false
            androidWebSettings.mediaPlaybackRequiresUserGesture = false
            androidWebSettings.domStorageEnabled = true
            iOSWebSettings.allowsInlineMediaPlayback = true
            iOSWebSettings.mediaPlaybackRequiresUserAction = false
            iOSWebSettings.backgroundColor = Color.Black
            desktopWebSettings.autoplayWithoutUserInteraction = true
            wasmJSWebSettings.backgroundColor = Color.Black
            wasmJSWebSettings.borderStyle = "none"
        }
    }

    val uriHandler = LocalUriHandler.current
    val currentUriHandler = rememberUpdatedState(uriHandler)
    val interceptor =
        remember(origin) {
            object : RequestInterceptor {
                override fun onInterceptUrlRequest(
                    request: WebRequest,
                    navigator: WebViewNavigator,
                ): WebRequestInterceptResult {
                    // The player page itself loads; anything else leaves for the browser.
                    if (request.url.startsWith(origin)) return WebRequestInterceptResult.Allow
                    runCatching { currentUriHandler.value.openUri(request.url) }
                    return WebRequestInterceptResult.Reject
                }
            }
        }
    val navigator = rememberWebViewNavigator(requestInterceptor = interceptor)
    val bridge = rememberWebViewJsBridge(navigator)

    DisposableEffect(state, navigator, bridge) {
        val handler =
            object : IJsMessageHandler {
                override fun methodName(): String = PAGE_MESSAGE_METHOD

                override fun handle(
                    message: JsMessage,
                    navigator: WebViewNavigator?,
                    callback: (String) -> Unit,
                ) {
                    state.onPageMessage(message.params)
                }
            }
        bridge.register(handler)
        state.attach { script, callback -> navigator.evaluateJavaScript(script, callback) }
        onDispose {
            bridge.unregister(handler)
            state.detach()
        }
    }

    // A new page (options changed) starts a new player: commands wait for its "ready".
    DisposableEffect(state, html) {
        onDispose { state.onPageReset() }
    }

    WebView(
        state = webViewState,
        modifier = modifier,
        navigator = navigator,
        webViewJsBridge = bridge,
        content = overlay,
    )
}

/** The application's identifier, the domain of the player page's origin. */
@Composable
internal expect fun defaultAppIdentifier(): String
