package dev.nucleusframework.webview.torture

import dev.nucleusframework.webview.cookie.Cookie
import dev.nucleusframework.webview.request.RequestInterceptor
import dev.nucleusframework.webview.request.WebRequest
import dev.nucleusframework.webview.request.WebRequestInterceptResult
import dev.nucleusframework.webview.web.LoadingState
import dev.nucleusframework.webview.web.WebContent
import dev.nucleusframework.webview.web.WebViewNavigator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/*
 * Scenarios for what some engines do and others do not (yet): each OS lists the ones it runs in
 * TortureOs.scenarios. WebView2 reports no load errors, keeps profiles per folder its own way
 * (its own data-dir scenario) and serializes strings through UTF-8.
 */

/** The page's own background shows: a stylesheet once forced every page white. */
internal fun pageBackground(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#c62828"), 10, 10, 200, 150))
    check(h.ready(slot), "WebView finished loading")
    Thread.sleep(500)
    val shot =
        runBlocking {
            withTimeoutOrNull(10_000) {
                withContext(Dispatchers.Main) { slot.state.webView!!.captureScreenshotOrNull() }
            }
        }
    val image =
        shot?.let {
            runCatching {
                org.jetbrains.skia.Image
                    .makeFromEncoded(it)
            }.getOrNull()
        }
    check(image != null, "the WebView can be captured")
    image ?: return
    val bitmap =
        org.jetbrains.skia.Bitmap
            .makeFromImage(image)
    val argb = bitmap.getColor(image.width / 2, image.height / 2)
    val r = (argb shr 16) and 0xFF
    val g = (argb shr 8) and 0xFF
    val b = argb and 0xFF
    check(r > 150 && g < 90 && b < 90, "the page's red background is what shows (rgb $r,$g,$b)")
}

/**
 * A data directory names a profile of its own: two WebViews on the same directory share
 * cookies, a WebView on another one (or incognito) does not see them.
 */
internal fun dataDirectories(h: Harness) {
    val run = System.nanoTime().toString()
    val root = System.getProperty("java.io.tmpdir") + "/nucleus-webview-torture"

    fun slot(
        id: Int,
        dir: String?,
        incognito: Boolean = false,
    ) = h.add(
        Slot(id, page(id, "#fafafa"), 10 + (id - 1) * 160, 10, 150, 100, settings = {
            it.desktopWebSettings.dataDirectory = dir
            it.desktopWebSettings.incognito = incognito
        }),
    )
    val a1 = slot(1, "$root/a-$run")
    val a2 = slot(2, "$root/a-$run")
    val b = slot(3, "$root/b-$run")
    val private = slot(4, "$root/a-$run", incognito = true)
    listOf(a1, a2, b, private).forEach { check(h.ready(it), "WebView ${it.id} finished loading") }
    val url = "https://store.example.test/"
    val names =
        runBlocking {
            withTimeoutOrNull(10_000) {
                a1.state.cookieManager.setCookie(url, Cookie("k", run, domain = "store.example.test", path = "/"))
                listOf(a2, b, private).map { s ->
                    s.state.cookieManager.getCookies(url).any {
                        it.name == "k" &&
                            it.value == run
                    }
                }
            }
        }
    check(names != null, "cookie calls completed")
    names ?: return
    check(names[0], "a WebView on the same data directory sees the cookie")
    check(!names[1], "a WebView on another data directory does not")
    check(!names[2], "an incognito WebView does not")
}

/** HTML holding a lone surrogate still loads (it used to load nothing at all on macOS). */
internal fun lossyHtml(h: Harness) {
    val slot = h.add(Slot(1, "<html><head><title>lone \uD800 ok</title></head><body>x</body></html>", 10, 10, 200, 150))
    check(h.ready(slot), "WebView finished loading")
    val title = h.jsString(slot, "document.title")
    check(title == "lone � ok", "the page loads with U+FFFD in place of the surrogate ($title)")
}

/**
 * A failed load lands in errorsForCurrentRequest (ComposeNativeWebview#69); the next request
 * starts clean, and a navigation refused by the interceptor is no error.
 */
internal fun loadError(h: Harness) {
    val refuse =
        object : RequestInterceptor {
            override fun onInterceptUrlRequest(
                request: WebRequest,
                navigator: WebViewNavigator,
            ): WebRequestInterceptResult =
                if ("blocked" in request.url) WebRequestInterceptResult.Reject else WebRequestInterceptResult.Allow
        }
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 300, 200, interceptor = refuse))
    check(h.ready(slot), "WebView finished loading")
    check(slot.state.errorsForCurrentRequest.isEmpty(), "a page that loads reports no error")
    // A port nothing listens on: the connection is refused at once, without any network.
    val port = java.net.ServerSocket(0).use { it.localPort }
    onMain { slot.state.webView!!.loadUrl("http://127.0.0.1:$port/") }
    check(
        waitFor(10_000) {
            slot.state.errorsForCurrentRequest.isNotEmpty() && slot.state.loadingState is LoadingState.Finished
        },
        "a refused connection is reported (${slot.state.errorsForCurrentRequest.toList()}, ${slot.state.loadingState})",
    )
    check(
        slot.state.errorsForCurrentRequest.all { it.isFromMainFrame && it.description.isNotBlank() },
        "the error says what failed (${slot.state.errorsForCurrentRequest.toList()})",
    )
    onMain { slot.state.content = WebContent.Data(page(2, "#fafafa")) }
    check(waitFor(10_000) { h.jsString(slot, "document.title") == "T2" }, "the next page loads")
    check(
        waitFor(3000) { slot.state.errorsForCurrentRequest.isEmpty() },
        "and the error of the previous request is gone (${slot.state.errorsForCurrentRequest.toList()})",
    )
    onMain { slot.state.webView!!.loadUrl("https://blocked.example.invalid/") }
    Thread.sleep(1500)
    check(
        slot.state.errorsForCurrentRequest.isEmpty(),
        "a navigation the interceptor refused is no error (${slot.state.errorsForCurrentRequest.toList()})",
    )
}
