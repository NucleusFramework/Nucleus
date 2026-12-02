@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.webview.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.viewinterop.HtmlElementView
import kotlinx.browser.document
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.w3c.dom.HTMLIFrameElement
import org.w3c.dom.events.Event

/**
 * A Composable that renders HTML content in an iframe.
 *
 * The iframe is composed with Compose's own HTML interop ([HtmlElementView]): Compose places it in
 * the viewport's interop layer at this composable's position and size, clips it to the clip of
 * its parents (a scrolled-away part is cut off, a fully hidden one is hidden), and bridges its
 * focus with Compose's (Tab / Shift+Tab move in and out of it). Like any HTML interop element, it
 * sits above the Compose canvas and receives the pointer events over its area. Moving it with
 * `movableContentOf` reloads its page: the browser reloads an iframe moved in the DOM.
 *
 * @param state The state of the HTML view
 * @param modifier The modifier for this composable
 * @param navigator The navigator for HTML navigation events
 * @param onCreated Callback invoked when the iframe is created, before it is attached to the page
 * @param onDispose Callback invoked when the iframe leaves the composition for good
 */
@Composable
public fun HtmlView(
    state: HtmlViewState,
    modifier: Modifier = Modifier,
    navigator: HtmlViewNavigator = rememberHtmlViewNavigator(),
    onCreated: (HTMLIFrameElement) -> Unit = {},
    onDispose: (HTMLIFrameElement) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    // One per iframe: HtmlElementView creates a new iframe each time it enters the composition.
    val session = remember { IframeSession() }
    val focusManager = LocalFocusManager.current

    HtmlElementView(
        factory = {
            val iframe = document.createElement("iframe") as HTMLIFrameElement
            iframe.tabIndex = 0
            iframe.style.apply {
                display = "block"
                border = "none"
                margin = "0px"
                width = "100%"
                height = "100%"
                overflowX = "auto"
                overflowY = "auto"
                backgroundColor = "white"
            }
            session.start(iframe, state, navigator, scope) { backward ->
                focusManager.moveFocus(if (backward) FocusDirection.Previous else FocusDirection.Next)
            }
            state.htmlElement = iframe
            // Settings (border, background, sandbox) are applied here, after the defaults above.
            onCreated(iframe)
            iframe
        },
        modifier = modifier,
        update = { iframe -> session.apply(iframe, state.content, state) },
        onRelease = { iframe ->
            session.stop()
            onDispose(iframe)
            if (state.htmlElement === iframe) {
                state.htmlElement = null
                state.loadingState = HtmlLoadingState.Initializing
            }
        },
    )
}

/** The listeners, navigation collector and last applied content of one iframe. */
private class IframeSession {
    private var navigation: Job? = null
    private var lastAppliedContent: HtmlContent? = null
    private var detach: (() -> Unit)? = null

    fun start(
        iframe: HTMLIFrameElement,
        state: HtmlViewState,
        navigator: HtmlViewNavigator,
        scope: CoroutineScope,
        onFocusExit: (backward: Boolean) -> Unit,
    ) {
        stop()
        lastAppliedContent = null
        val onLoad: (Event) -> Unit = { onLoaded(iframe, state) }
        val onError: (Event) -> Unit = {
            state.loadingState = HtmlLoadingState.Finished(isError = true, errorMessage = "Failed to load content")
        }
        iframe.addEventListener("load", onLoad)
        iframe.addEventListener("error", onError)
        val stopFocusForwarding = forwardFocusIntoPage(iframe, onFocusExit)
        detach = {
            iframe.removeEventListener("load", onLoad)
            iframe.removeEventListener("error", onError)
            callJs(stopFocusForwarding)
        }
        navigation = scope.launch { navigator.handleNavigationEvents(iframe) }
    }

    fun stop() {
        detach?.invoke()
        detach = null
        navigation?.cancel()
        navigation = null
    }

    /** Loads [content] into [iframe] unless it is the content already loaded. */
    fun apply(
        iframe: HTMLIFrameElement,
        content: HtmlContent,
        state: HtmlViewState,
    ) {
        if (content == lastAppliedContent) return
        lastAppliedContent = content
        when (content) {
            is HtmlContent.Url -> {
                iframe.navigateTo(content.url)
                state.loadingState = HtmlLoadingState.Loading
            }

            is HtmlContent.Data -> {
                iframe.srcdoc = content.data
                state.loadingState = HtmlLoadingState.Loading
                addContentIdentifierJs(iframe)
            }

            // POST requests are not supported by an iframe.
            is HtmlContent.Post -> Unit

            HtmlContent.NavigatorOnly -> Unit
        }
    }

    private fun onLoaded(
        iframe: HTMLIFrameElement,
        state: HtmlViewState,
    ) {
        state.loadingState = HtmlLoadingState.Finished()
        when (val content = state.content) {
            is HtmlContent.Url -> {
                // A same-origin page reports where it really is (after back, forward or a link);
                // a cross-origin one cannot be inspected: report the URL last requested, which
                // the navigator may have changed since the content was set.
                val href = sameOriginHref(iframe)
                val url = href ?: iframe.src.ifEmpty { content.url }
                if (url != "about:blank") {
                    state.lastLoadedUrl = url
                }
                state.pageTitle = if (href != null) sameOriginTitle(iframe) else null
            }

            is HtmlContent.Data -> {
                // srcdoc is same-origin unless a sandbox takes that away.
                sameOriginTitle(iframe)?.let { state.pageTitle = it }
                val href = sameOriginHref(iframe) ?: iframe.src
                if (href != "about:blank") {
                    state.lastLoadedUrl = href
                }
            }

            else -> Unit
        }
    }
}

/**
 * Composable for displaying a URL in an HtmlView
 */
@Composable
public fun HtmlViewUrl(
    url: String,
    modifier: Modifier = Modifier,
    headers: Map<String, String> = emptyMap(),
    navigator: HtmlViewNavigator = rememberHtmlViewNavigator(),
) {
    val state = rememberHtmlViewState()

    LaunchedEffect(url, headers) {
        state.content = HtmlContent.Url(url, headers)
    }

    HtmlView(
        state = state,
        modifier = modifier,
        navigator = navigator,
    )
}

/**
 * Composable for displaying HTML content in an HtmlView
 */
@Composable
public fun HtmlViewContent(
    htmlContent: String,
    modifier: Modifier = Modifier,
    baseUrl: String? = null,
    navigator: HtmlViewNavigator = rememberHtmlViewNavigator(),
) {
    val state = rememberHtmlViewState()

    LaunchedEffect(htmlContent, baseUrl) {
        state.content = HtmlContent.Data(htmlContent, baseUrl)
    }

    HtmlView(
        state = state,
        modifier = modifier,
        navigator = navigator,
        onCreated = {},
        onDispose = {},
    )
}

/**
 * Create and remember an HtmlViewState instance
 */
@Composable
public fun rememberHtmlViewState(): HtmlViewState = remember { HtmlViewState() }

/**
 * Points the iframe at [url]. A `srcdoc` attribute wins over `src`, so the one an earlier
 * HTML load left is removed first: without that, a URL loaded after HTML data never shows.
 */
internal fun HTMLIFrameElement.navigateTo(url: String) {
    removeAttribute("srcdoc")
    src = url
}

/** The iframe's current address, or null when its page is cross-origin (or not there yet). */
private fun sameOriginHref(iframe: HTMLIFrameElement): String? =
    try {
        iframe.contentWindow?.location?.href
    } catch (_: Throwable) {
        null
    }

private fun sameOriginTitle(iframe: HTMLIFrameElement): String? =
    try {
        iframe.contentDocument?.title
    } catch (_: Throwable) {
        null
    }

/**
 * Compose's interop focus hands Tab / Shift+Tab focus to the iframe element, which leaves keys
 * going to the page's body. When the iframe gains focus that way, focus moves on to the page's
 * first focusable element (its last one after Shift+Tab). A focus already inside the page (a
 * click) is left alone; a cross-origin page only gets its window focused, its content being out
 * of reach. A Tab leaving a same-origin page calls [onExit] (true for Shift+Tab) with the keyboard
 * back on Compose's canvas. Returns the function that removes the listeners.
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun forwardFocusIntoPage(
    iframe: HTMLIFrameElement,
    onExit: (backward: Boolean) -> Unit,
): JsAny =
    js(
        //language=javascript
        """(function () {
            var focusables = function (doc) {
                var selector = 'a[href], area[href], button:not([disabled]), select:not([disabled]), ' +
                    'textarea:not([disabled]), input:not([disabled]):not([type="hidden"]), iframe, ' +
                    '[contenteditable]:not([contenteditable="false"]), [tabindex]:not([tabindex="-1"])';
                return Array.prototype.filter.call(doc.querySelectorAll(selector), function (el) {
                    return el.tabIndex >= 0 && el.getClientRects().length > 0;
                });
            };
            // The interop layer sits beside the shadow host that holds Compose's canvas.
            var composeCanvas = function () {
                for (var el = iframe.parentElement; el; el = el.parentElement) {
                    for (var i = 0; i < el.children.length; i++) {
                        var root = el.children[i].shadowRoot;
                        var canvas = root ? root.querySelector('canvas') : null;
                        if (canvas) return canvas;
                    }
                }
                return null;
            };
            var backward = false;
            // Capture on the host window: the Tab reaches it before the iframe gains focus.
            var onKey = function (e) { if (e.key === 'Tab') backward = e.shiftKey; };
            window.addEventListener('keydown', onKey, true);
            var onFocus = function () {
                var doc = null;
                try { doc = iframe.contentDocument; } catch (e) { doc = null; }
                if (!doc) {
                    try { iframe.contentWindow.focus(); } catch (e) {}
                    return;
                }
                var active = doc.activeElement;
                if (active && active !== doc.body && active !== doc.documentElement) return;
                var candidates = focusables(doc);
                var target = backward ? candidates[candidates.length - 1] : candidates[0];
                if (target) target.focus(); else iframe.contentWindow.focus();
            };
            iframe.addEventListener('focus', onFocus);
            // Keys typed in the page never reach the host, and focus leaving the page raises no
            // blur on the iframe element: Compose would keep its focus on the WebView. A Tab off
            // the page's last focusable element (Shift+Tab off its first) is therefore handled
            // here: focus goes back to Compose's canvas, and Compose moves its own focus on.
            var onInnerKey = function (e) {
                if (e.key !== 'Tab' || e.defaultPrevented) return;
                var doc = e.target.ownerDocument || e.target;
                var candidates = focusables(doc);
                var edge = e.shiftKey ? candidates[0] : candidates[candidates.length - 1];
                var active = doc.activeElement;
                var onBody = !active || active === doc.body || active === doc.documentElement;
                if (!onBody && active !== edge) return;
                var canvas = composeCanvas();
                if (!canvas) return;
                e.preventDefault();
                canvas.focus();
                onExit(e.shiftKey);
            };
            var innerDoc = null;
            var attachInner = function () {
                var doc = null;
                try { doc = iframe.contentDocument; } catch (e) { doc = null; }
                if (doc === innerDoc) return;
                if (innerDoc) innerDoc.removeEventListener('keydown', onInnerKey, true);
                innerDoc = doc;
                if (innerDoc) innerDoc.addEventListener('keydown', onInnerKey, true);
            };
            iframe.addEventListener('load', attachInner);
            return function () {
                window.removeEventListener('keydown', onKey, true);
                iframe.removeEventListener('focus', onFocus);
                iframe.removeEventListener('load', attachInner);
                if (innerDoc) innerDoc.removeEventListener('keydown', onInnerKey, true);
            };
        })()""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun callJs(fn: JsAny): Unit = js("fn()")
