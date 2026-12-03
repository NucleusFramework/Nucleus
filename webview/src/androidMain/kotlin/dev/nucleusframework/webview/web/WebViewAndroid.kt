package dev.nucleusframework.webview.web

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import dev.nucleusframework.webview.jsbridge.WebViewJsBridge
import dev.nucleusframework.webview.request.WebRequest
import dev.nucleusframework.webview.request.WebRequestInterceptResult
import dev.nucleusframework.webview.setting.WebSettings

/** Hosts an `android.webkit.WebView` in an `AndroidView`, with [content] drawn over it. */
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
    AndroidWebViewContainer(
        state = state,
        modifier = modifier,
        navigator = navigator,
        webViewJsBridge = webViewJsBridge,
        onCreated = onCreated,
        onDispose = onDispose,
        factory = { ctx -> factory(WebViewFactoryParam(ctx)) },
        content = content,
    )
}

/** The [context] a factory creates its `android.webkit.WebView` with. */
public actual data class WebViewFactoryParam(
    val context: Context,
)

/** Creates a plain `android.webkit.WebView`. */
public actual fun defaultWebViewFactory(param: WebViewFactoryParam): NativeWebView = WebView(param.context)

@Composable
private fun AndroidWebViewContainer(
    state: WebViewState,
    modifier: Modifier,
    navigator: WebViewNavigator,
    webViewJsBridge: WebViewJsBridge?,
    onCreated: (WebView) -> Unit,
    onDispose: (WebView) -> Unit,
    factory: (Context) -> WebView,
    content: @Composable () -> Unit,
) {
    if (LocalWebViewFactory.current != null) {
        val context = LocalContext.current
        BoxWithConstraints(modifier) {
            val scope = rememberCoroutineScope()
            // Still need to create the native webview to satisfy onCreated and state.webView
            // But don't show it. Note: WebView might need a real context.
            // In tests, the context from the factory should be fine.
            remember(state) {
                factory(context).apply {
                    onCreated(this)
                    val androidWebView =
                        AndroidWebView(
                            nativeWebView = this,
                            scope = scope,
                            webViewJsBridge = webViewJsBridge,
                        )
                    state.webView = androidWebView
                    webViewJsBridge?.webView = androidWebView
                }
            }
            content()
        }
    } else {
        BoxWithConstraints(modifier) {
            val width =
                if (constraints.hasFixedWidth) {
                    ViewGroup.LayoutParams.MATCH_PARENT
                } else {
                    ViewGroup.LayoutParams.WRAP_CONTENT
                }
            val height =
                if (constraints.hasFixedHeight) {
                    ViewGroup.LayoutParams.MATCH_PARENT
                } else {
                    ViewGroup.LayoutParams.WRAP_CONTENT
                }

            val layoutParams = FrameLayout.LayoutParams(width, height)
            val client = remember { AndroidWebViewClient(state, navigator) }
            val fileChooser = rememberAndroidFileChooser()
            val permissions = remember { AndroidPermissionRequests() }
            val chromeClient = remember { AndroidWebChromeClient(state, navigator, fileChooser, permissions) }
            val scope = rememberCoroutineScope()

            AndroidView(
                factory = { context ->
                    factory(context).apply {
                        onCreated(this)

                        this.layoutParams = layoutParams
                        this.webViewClient = client
                        this.webChromeClient = chromeClient

                        configureSettings(this, state.webSettings)
                        setBackgroundColor(state.webSettings.backgroundColor.toArgb())

                        val androidWebView = AndroidWebView(this, scope, webViewJsBridge)
                        state.webView = androidWebView
                        webViewJsBridge?.webView = androidWebView
                    }
                },
                modifier = Modifier.fillMaxSize(),
                update = { webView ->
                    webView.layoutParams = layoutParams
                    configureSettings(webView, state.webSettings)
                    webView.setBackgroundColor(state.webSettings.backgroundColor.toArgb())
                },
                onRelease = { webView ->
                    permissions.denyAll()
                    state.webView = null
                    webViewJsBridge?.webView = null
                    webView.stopLoading()
                    webView.webChromeClient = null
                    webView.destroy()
                    onDispose(webView)
                },
            )
            content()
        }
    }
}

private fun configureSettings(
    webView: WebView,
    settings: WebSettings,
) {
    webView.settings.apply {
        javaScriptEnabled = settings.isJavaScriptEnabled
        userAgentString = settings.customUserAgentString
        setSupportZoom(settings.supportZoom)
        allowFileAccessFromFileURLs = settings.allowFileAccessFromFileURLs
        allowUniversalAccessFromFileURLs = settings.allowUniversalAccessFromFileURLs

        settings.androidWebSettings.let {
            allowFileAccess = it.allowFileAccess
            textZoom = it.textZoom
            useWideViewPort = it.useWideViewPort
            domStorageEnabled = it.domStorageEnabled
        }
    }
}

private class AndroidWebViewClient(
    private val state: WebViewState,
    private val navigator: WebViewNavigator,
) : WebViewClient() {
    private var isRedirect = false

    override fun onPageStarted(
        view: WebView,
        url: String?,
        favicon: Bitmap?,
    ) {
        super.onPageStarted(view, url, favicon)
        state.loadingState = LoadingState.Loading(0f)
        state.errorsForCurrentRequest.clear()
        state.pageTitle = null
        state.lastLoadedUrl = url

        val supportZoom = if (state.webSettings.supportZoom) "yes" else "no"
        val script =
            "var meta = document.createElement('meta');meta.setAttribute('name', 'viewport');meta.setAttribute('content', 'width=device-width, initial-scale=${state.webSettings.zoomLevel}, maximum-scale=10.0, minimum-scale=0.1,user-scalable=$supportZoom');document.getElementsByTagName('head')[0].appendChild(meta);"
        view.evaluateJavascript(script, null)

        val removeHighlightScript =
            """
            var style = document.createElement('style');
            style.innerHTML = '* { -webkit-tap-highlight-color: transparent; -webkit-touch-callout: none; -webkit-user-select: none; }';
            document.head.appendChild(style);
            """.trimIndent()
        view.evaluateJavascript(removeHighlightScript, null)
    }

    override fun onPageFinished(
        view: WebView,
        url: String?,
    ) {
        super.onPageFinished(view, url)
        state.loadingState = LoadingState.Finished
        state.lastLoadedUrl = url
    }

    override fun doUpdateVisitedHistory(
        view: WebView,
        url: String?,
        isReload: Boolean,
    ) {
        super.doUpdateVisitedHistory(view, url, isReload)
        navigator.canGoBack = view.canGoBack()
        navigator.canGoForward = view.canGoForward()
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest?,
        error: WebResourceError?,
    ) {
        super.onReceivedError(view, request, error)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || error == null) return
        state.errorsForCurrentRequest.add(
            WebViewError(
                code = error.errorCode,
                description = error.description?.toString().orEmpty(),
                isFromMainFrame = request?.isForMainFrame ?: false,
            ),
        )
    }

    override fun shouldOverrideUrlLoading(
        view: WebView?,
        request: WebResourceRequest?,
    ): Boolean {
        if (isRedirect || request == null || navigator.requestInterceptor == null) {
            isRedirect = false
            return super.shouldOverrideUrlLoading(view, request)
        }

        val isRedirectRequest =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                request.isRedirect
            } else {
                false
            }

        val webRequest =
            WebRequest(
                url = request.url.toString(),
                headers = request.requestHeaders?.toMutableMap() ?: mutableMapOf(),
                isForMainFrame = request.isForMainFrame,
                isRedirect = isRedirectRequest,
                method = request.method ?: "GET",
            )

        return when (val result = navigator.requestInterceptor.onInterceptUrlRequest(webRequest, navigator)) {
            WebRequestInterceptResult.Allow -> false
            WebRequestInterceptResult.Reject -> true
            is WebRequestInterceptResult.Modify -> {
                isRedirect = true
                result.request.let { modified ->
                    navigator.stopLoading()
                    navigator.loadUrl(modified.url, modified.headers)
                }
                true
            }
        }
    }
}

private class AndroidWebChromeClient(
    private val state: WebViewState,
    private val navigator: WebViewNavigator,
    private val fileChooser: AndroidFileChooser,
    private val permissions: AndroidPermissionRequests,
) : WebChromeClient() {
    private var lastUrl: String? = null

    override fun onPermissionRequest(request: PermissionRequest) {
        permissions.handle(request, state.onPermissionRequest)
    }

    override fun onPermissionRequestCanceled(request: PermissionRequest) {
        permissions.cancel(request)
    }

    override fun onShowFileChooser(
        webView: WebView,
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: FileChooserParams,
    ): Boolean = fileChooser.show(filePathCallback, fileChooserParams)

    override fun onReceivedTitle(
        view: WebView,
        title: String?,
    ) {
        super.onReceivedTitle(view, title)
        state.pageTitle = title
        state.lastLoadedUrl = view.url
    }

    override fun onProgressChanged(
        view: WebView,
        newProgress: Int,
    ) {
        super.onProgressChanged(view, newProgress)
        if (state.loadingState is LoadingState.Finished && view.url == lastUrl) return
        state.loadingState =
            if (newProgress >= 100) {
                LoadingState.Finished
            } else {
                LoadingState.Loading(newProgress / 100.0f)
            }
        lastUrl = view.url
        navigator.canGoBack = view.canGoBack()
        navigator.canGoForward = view.canGoForward()
    }
}
