package dev.nucleusframework.webview.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import dev.nucleusframework.webview.cookie.CookieManager
import dev.nucleusframework.webview.cookie.WebViewCookieManager
import dev.nucleusframework.webview.permission.WebPermissionRequest
import dev.nucleusframework.webview.setting.WebSettings

/**
 * Observable state of a [WebView]: the [content] to show, and the loading state, title, URL and errors
 * the WebView reports back.
 */
@Stable
public class WebViewState(
    webContent: WebContent,
) {
    public var lastLoadedUrl: String? by mutableStateOf(null)
        internal set

    public var content: WebContent by mutableStateOf(webContent)

    public var loadingState: LoadingState by mutableStateOf(LoadingState.Initializing)
        internal set

    public val isLoading: Boolean
        get() = loadingState !is LoadingState.Finished

    public var pageTitle: String? by mutableStateOf(null)
        internal set

    public val errorsForCurrentRequest: SnapshotStateList<WebViewError> = mutableStateListOf()

    public val webSettings: WebSettings by mutableStateOf(WebSettings())

    public var webView: IWebView? by mutableStateOf(null)
        internal set

    public val cookieManager: CookieManager by mutableStateOf(WebViewCookieManager())

    /**
     * Handler for web page media permission requests (camera, microphone, display capture).
     *
     * On Linux (WebKitGTK) and Android (`android.webkit.WebView`), requests are denied by default
     * when `null`; when set, the handler receives each [WebPermissionRequest] and answers it with
     * [WebPermissionRequest.grant] or [WebPermissionRequest.deny] synchronously or asynchronously.
     * On Windows, macOS and iOS, the platform engine presents its own permission prompts.
     */
    public var onPermissionRequest: ((WebPermissionRequest) -> Unit)? by mutableStateOf(null)
}

/**
 * Remembers a [WebViewState] showing [url]; a new [url] or [additionalHttpHeaders] loads again.
 * [extraSettings] is applied to [WebViewState.webSettings] after every composition.
 */
@Composable
public fun rememberWebViewState(
    url: String,
    additionalHttpHeaders: Map<String, String> = emptyMap(),
    extraSettings: WebSettings.() -> Unit = {},
): WebViewState {
    val state =
        remember {
            WebViewState(WebContent.Url(url, additionalHttpHeaders))
        }
    // Sync only when caller inputs change. Assigning on every recomposition (the old
    // `.apply { content = … }` pattern) clobbers programmatic `state.content` updates
    // (e.g. visual suite C09) as soon as loadingState triggers a parent recompose.
    LaunchedEffect(url, additionalHttpHeaders) {
        state.content = WebContent.Url(url, additionalHttpHeaders)
    }
    SideEffect {
        extraSettings(state.webSettings)
    }
    return state
}

/** Remembers a [WebViewState] showing the HTML [data]; changing any argument loads it again. */
@Composable
public fun rememberWebViewStateWithHTMLData(
    data: String,
    baseUrl: String? = null,
    encoding: String = "utf-8",
    mimeType: String? = null,
    historyUrl: String? = null,
): WebViewState {
    val state =
        remember {
            WebViewState(WebContent.Data(data, baseUrl, encoding, mimeType, historyUrl))
        }
    LaunchedEffect(data, baseUrl, encoding, mimeType, historyUrl) {
        state.content = WebContent.Data(data, baseUrl, encoding, mimeType, historyUrl)
    }
    return state
}

/**
 * Remembers a [WebViewState] showing the HTML file [fileName], located as [readType] describes;
 * changing either loads it again.
 */
@Composable
public fun rememberWebViewStateWithHTMLFile(
    fileName: String,
    readType: WebViewFileReadType,
): WebViewState {
    val state =
        remember {
            WebViewState(WebContent.File(fileName, readType))
        }
    LaunchedEffect(fileName, readType) {
        state.content = WebContent.File(fileName, readType)
    }
    return state
}
