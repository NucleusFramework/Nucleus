@file:OptIn(ExperimentalComposeUiApi::class, ExperimentalWasmJsInterop::class)

package dev.nucleusframework.webviewwebdemo

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.HtmlElementView
import androidx.compose.ui.window.ComposeViewport
import dev.nucleusframework.webview.jsbridge.IJsMessageHandler
import dev.nucleusframework.webview.jsbridge.JsMessage
import dev.nucleusframework.webview.jsbridge.rememberWebViewJsBridge
import dev.nucleusframework.webview.web.WebView
import dev.nucleusframework.webview.web.WebViewNavigator
import dev.nucleusframework.webview.web.rememberWebViewNavigator
import dev.nucleusframework.webview.web.rememberWebViewState
import dev.nucleusframework.webview.web.rememberWebViewStateWithHTMLData
import kotlinx.browser.document
import kotlinx.coroutines.flow.MutableSharedFlow
import org.w3c.dom.HTMLInputElement

/** Commands sent from the browser console: `wvCmd("scenario:lazy")`. */
private val commands = MutableSharedFlow<String>(extraBufferCapacity = 64)

private var scenario by mutableStateOf(
    kotlinx.browser.window.location.hash
        .removePrefix("#")
        .ifEmpty { "scroll" },
)

fun main() {
    installCommand { commands.tryEmit(it) }
    ComposeViewport(document.getElementById("app")!!) {
        LaunchedEffect(Unit) {
            commands.collect { cmd -> if (cmd.startsWith("scenario:")) scenario = cmd.removePrefix("scenario:") }
        }
        LaunchedEffect(Unit) { snapshotFlow { scenario }.collect { report("scenario", it) } }
        Column(Modifier.fillMaxSize().background(Color(0xFFFAFAFA))) {
            BasicText("scenario: $scenario", Modifier.height(24.dp).padding(4.dp))
            Box(Modifier.fillMaxSize()) {
                when (scenario) {
                    "scroll" -> ScrollScenario()
                    "lazy" -> LazyScenario()
                    "multi" -> MultiScenario()
                    "nav" -> NavScenario()
                    "focus" -> FocusScenario(withWebView = true)
                    "focus0" -> FocusScenario(withWebView = false)
                    "focusRaw" -> FocusScenario(withWebView = false, rawInput = true)
                    "move" -> MoveScenario()
                    "bg" -> BackgroundScenario()
                    else -> BasicText("unknown scenario")
                }
            }
        }
    }
}

/** A WebView showing a page titled [name], whose Compose bounds are reported as `bounds:<name>`. */
@Composable
private fun NamedWebView(
    name: String,
    modifier: Modifier,
) {
    val state = rememberWebViewStateWithHTMLData(page(name))
    val density = LocalDensity.current.density
    WebView(
        state = state,
        modifier =
            modifier.border(1.dp, Color.Red).onGloballyPositioned { c ->
                val p = c.positionInWindow()
                val b = c.boundsInWindow()
                report(
                    "bounds:$name",
                    "${p.x / density},${p.y / density},${c.size.width / density},${c.size.height / density}|" +
                        "${b.left / density},${b.top / density},${b.right / density},${b.bottom / density}",
                )
            },
    )
}

private fun page(name: String): String =
    "<!DOCTYPE html><html><head><title>$name</title></head>" +
        "<body style=\"margin:0;background:#cfc\"><b>$name</b> <input id=\"in\"> <input id=\"in2\"></body></html>"

@Composable
private fun ScrollScenario() {
    val scroll = rememberScrollState()
    LaunchedEffect(Unit) {
        commands.collect { if (it.startsWith("scroll:")) scroll.scrollTo(it.removePrefix("scroll:").toInt()) }
    }
    Column {
        Box(Modifier.fillMaxWidth().height(50.dp).background(Color(0xFFFFE0B2))) { BasicText("fixed header") }
        Box(Modifier.fillMaxWidth().height(400.dp).verticalScroll(scroll)) {
            Column {
                Spacer(Modifier.height(300.dp))
                NamedWebView("S1", Modifier.fillMaxWidth().height(200.dp))
                Spacer(Modifier.height(800.dp))
            }
        }
        Box(Modifier.fillMaxWidth().height(50.dp).background(Color(0xFFB3E5FC))) { BasicText("fixed footer") }
    }
}

@Composable
private fun LazyScenario() {
    val list = rememberLazyListState()
    LaunchedEffect(Unit) {
        commands.collect {
            when {
                it.startsWith("lazy:") -> list.scrollToItem(it.removePrefix("lazy:").toInt())
                it.startsWith("lazyBy:") -> list.scrollBy(it.removePrefix("lazyBy:").toFloat())
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize(), state = list) {
        items(30) { i ->
            if (i % 3 == 0) {
                NamedWebView("L$i", Modifier.fillMaxWidth().height(150.dp))
            } else {
                Box(Modifier.fillMaxWidth().height(100.dp).background(Color(0xFFE1BEE7))) { BasicText("row $i") }
            }
        }
    }
}

@Composable
private fun MultiScenario() {
    val names = remember { mutableStateListOf("M1", "M2") }
    var next by remember { mutableStateOf(3) }
    var shown by remember { mutableStateOf(true) }
    var width by remember { mutableStateOf(400) }
    LaunchedEffect(Unit) {
        commands.collect {
            when {
                it == "insert" -> names.add(0, "M${next++}")
                it == "append" -> names.add("M${next++}")
                it == "removeFirst" -> if (names.isNotEmpty()) names.removeAt(0)
                it == "toggle" -> shown = !shown
                it.startsWith("width:") -> width = it.removePrefix("width:").toInt()
                // Flips visibility once per frame: the iframe is created and released n times.
                it.startsWith("flap:") ->
                    repeat(it.removePrefix("flap:").toInt()) {
                        withFrameNanos { shown = !shown }
                    }
                it.startsWith("wobble:") ->
                    repeat(it.removePrefix("wobble:").toInt()) { f ->
                        withFrameNanos { width = 200 + (f * 37) % 500 }
                    }
            }
        }
    }
    if (shown) {
        Column {
            for (name in names) {
                key(name) { NamedWebView(name, Modifier.width(width.dp).height(120.dp).padding(4.dp)) }
            }
        }
    }
}

@Composable
private fun NavScenario() {
    val state = rememberWebViewState("page1.html")
    val navigator = rememberWebViewNavigator()
    val bridge = rememberWebViewJsBridge(navigator)
    LaunchedEffect(bridge) {
        bridge.register(
            object : IJsMessageHandler {
                override fun methodName() = "echo"

                override fun handle(
                    message: JsMessage,
                    navigator: WebViewNavigator?,
                    callback: (String) -> Unit,
                ) {
                    report("bridge", message.params)
                    callback("echo:" + message.params)
                }
            },
        )
    }
    LaunchedEffect(navigator) {
        commands.collect {
            when {
                it == "back" -> navigator.navigateBack()
                it == "forward" -> navigator.navigateForward()
                it == "reload" -> navigator.reload()
                it.startsWith("load:") -> navigator.loadUrl(it.removePrefix("load:"))
                it.startsWith("html:") -> navigator.loadHtml(it.removePrefix("html:"))
                it.startsWith("eval:") ->
                    navigator.evaluateJavaScript(it.removePrefix("eval:")) { r -> report("eval", r) }
            }
        }
    }
    LaunchedEffect(state, navigator) {
        snapshotFlow {
            "${state.loadingState}|${state.lastLoadedUrl}|${state.pageTitle}|" +
                "${navigator.canGoBack}|${navigator.canGoForward}"
        }.collect { report("nav", it) }
    }
    WebView(state, Modifier.fillMaxSize().padding(8.dp), navigator = navigator, webViewJsBridge = bridge)
}

@Composable
private fun FocusScenario(
    withWebView: Boolean,
    rawInput: Boolean = false,
) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { snapshotFlow { "$first|$second" }.collect { report("fields", it) } }
    Column(Modifier.padding(8.dp)) {
        BasicTextField(
            first,
            { first = it },
            singleLine = true,
            modifier =
                Modifier
                    .width(300.dp)
                    .border(1.dp, Color.Blue)
                    .padding(4.dp)
                    .onFocusChanged { report("focus:first", it.isFocused.toString()) },
        )
        if (withWebView) NamedWebView("F", Modifier.width(500.dp).height(150.dp).padding(vertical = 8.dp))
        // Control: Compose's own HTML interop with a bare <input>, no WebView code involved.
        if (rawInput) {
            HtmlElementView(
                factory = { (document.createElement("input") as HTMLInputElement).apply { id = "raw" } },
                modifier = Modifier.width(300.dp).height(30.dp).padding(vertical = 4.dp),
            )
        }
        BasicTextField(
            second,
            { second = it },
            singleLine = true,
            modifier =
                Modifier
                    .width(300.dp)
                    .border(1.dp, Color.Blue)
                    .padding(4.dp)
                    .onFocusChanged { report("focus:second", it.isFocused.toString()) },
        )
    }
}

@Composable
private fun MoveScenario() {
    var left by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { commands.collect { if (it == "move") left = !left } }
    val content = remember { movableContentOf { NamedWebView("MV", Modifier.width(300.dp).height(200.dp)) } }
    Row {
        Column(Modifier.width(400.dp).height(300.dp).background(Color(0xFFDCEDC8))) { if (left) content() }
        Column(Modifier.width(400.dp).height(300.dp).background(Color(0xFFFFCDD2))) { if (!left) content() }
    }
}

@Composable
private fun BackgroundScenario() {
    val state = rememberWebViewStateWithHTMLData("<html><body style='margin:0'>transparent page</body></html>")
    state.webSettings.wasmJSWebSettings.backgroundColor = Color(0xFF112233)
    WebView(state, Modifier.width(300.dp).height(200.dp))
}

private fun report(
    key: String,
    value: String,
): Unit = js("{ (window.wv = window.wv || {})[key] = value; }")

private fun installCommand(handler: (String) -> Unit): Unit = js("{ window.wvCmd = function (c) { handler(c); }; }")
