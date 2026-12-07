package dev.nucleusframework.webview.torture

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferAction
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.DragAndDropTransferable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.NucleusApplicationScope
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.webview.cookie.Cookie
import dev.nucleusframework.webview.jsbridge.WebViewJsBridge
import dev.nucleusframework.webview.linux.LinuxTortureOs
import dev.nucleusframework.webview.macos.MacTortureOs
import dev.nucleusframework.webview.web.LoadingState
import dev.nucleusframework.webview.web.LocalWebViewFactory
import dev.nucleusframework.webview.web.NativeWebView
import dev.nucleusframework.webview.web.WebContent
import dev.nucleusframework.webview.web.WebView
import dev.nucleusframework.webview.web.WebViewFactoryParam
import dev.nucleusframework.webview.web.WebViewState
import dev.nucleusframework.webview.web.defaultWebViewFactory
import dev.nucleusframework.webview.windows.WindowsTortureOs
import dev.nucleusframework.window.tao.LocalTaoWindow
import dev.nucleusframework.window.tao.taoPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.system.exitProcess

/**
 * Child JVM of [WebViewTortureSuite]: a real `nucleusApplication` whose window hosts WebViews
 * (WebView2, WKWebView) through the public `WebView` composable, driven from a side thread.
 * Every oracle is read back from the page itself (JavaScript), from the engine or from the OS
 * ([TortureOs]), never from the backend's own bookkeeping. Prints `CHECK ok|fail <what>` and
 * `DONE`.
 *
 * Args: `<scenario> <seed> [iterations]`.
 */
private val failures = AtomicInteger()

internal fun check(
    ok: Boolean,
    what: String,
) {
    if (!ok) failures.incrementAndGet()
    println("CHECK ${if (ok) "ok" else "fail"} $what")
    System.out.flush()
}

internal fun log(what: String) {
    println("LOG $what")
    System.out.flush()
}

internal fun waitFor(
    timeoutMs: Long,
    probe: () -> Boolean,
): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (runCatching(probe).getOrDefault(false)) return true
        Thread.sleep(15)
    }
    return runCatching(probe).getOrDefault(false)
}

internal fun <T> onMain(block: suspend () -> T): T = runBlocking(Dispatchers.Main) { block() }

/** Strings that broke one bridge or another: NULs, astral planes, lone surrogates, size. */
internal val HOSTILE: List<String> =
    listOf(
        "plain",
        "",
        "emoji \uD83D\uDE00\uD83C\uDF89",
        "nul a\u0000b",
        "quote \" back \\ slash",
        "newline\nline\r\ntab\t",
        "rtl \u05E2\u05D1\u05E8\u05D9\u05EA",
        "lone \uD800 surrogate",
        "\u2028\u2029 separators",
        "</script><b>x</b>",
        "x".repeat(300_000),
    )

internal fun jsString(s: String): String = JsonPrimitive(s).toString()

/** [s] as a JavaScript string literal of ASCII only, safe inside an HTML `<script>`. */
internal fun asciiJsString(s: String): String =
    buildString(s.length + 2) {
        append('"')
        for (c in s) {
            when {
                c == '"' || c == '\\' -> append('\\').append(c)
                c == '<' || c.code < 0x20 || c.code > 0x7E -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }

/**
 * [s] with every lone surrogate replaced by U+FFFD: what an engine that serializes strings
 * through UTF-8 (Chromium) hands back. See [TortureOs.engineString].
 */
internal fun wellFormed(s: String): String =
    buildString {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate() -> {
                    append(c).append(s[i + 1])
                    i++
                }
                c.isSurrogate() -> append('�')
                else -> append(c)
            }
            i++
        }
    }

internal fun page(
    id: Int,
    color: String,
    body: String = "",
): String =
    """
    <!DOCTYPE html><html><head><meta charset="utf-8"><title>T$id</title></head>
    <body style="margin:0;background:$color;height:100vh"
          onmousedown="window.__clicks=(window.__clicks||0)+1">
    <div id="id">$id</div>$body
    </body></html>
    """.trimIndent()

internal class Slot(
    val id: Int,
    html: String,
    x: Int,
    y: Int,
    w: Int,
    h: Int,
    val bridge: WebViewJsBridge? = null,
    val window: Int = 1,
    val interceptor: dev.nucleusframework.webview.request.RequestInterceptor? = null,
    settings: (dev.nucleusframework.webview.setting.WebSettings) -> Unit = {},
    /** A 60 dp Compose button drawn over the WebView's top-left corner (its `content`). */
    val overlay: Boolean = false,
    /** Provided as [dev.nucleusframework.webview.web.LocalWebViewFactory] around the WebView. */
    val factory: ((WebViewFactoryParam) -> NativeWebView)? = null,
) {
    val overlayClicks = AtomicInteger()

    var state by mutableStateOf(WebViewState(WebContent.Data(html)).also { settings(it.webSettings) })
    var x by mutableStateOf(x)
    var y by mutableStateOf(y)
    var w by mutableStateOf(w)
    var h by mutableStateOf(h)

    /** Flipping it moves the WebView under another parent, recreating its composition group. */
    var alt by mutableStateOf(false)

    /** False takes the WebView out of the composition, as navigating away from its screen would. */
    var shown by mutableStateOf(true)

    /** Top-left of the slot in window pixels (Tao client area), from layout. */
    @Volatile var windowX: Int = -1

    @Volatile var windowY: Int = -1

    val backend: NativeWebView?
        get() = state.webView?.nativeWebView
}

internal class Harness(
    val os: TortureOs,
) {
    lateinit var scope: NucleusApplicationScope
    val slots = mutableStateListOf<Slot>()
    val composeClicks = AtomicInteger()

    /** Native handle of the main window ([dev.nucleusframework.window.tao.TaoWindow.nativeHandle]). */
    val window = AtomicReference(0L)
    val window2 = AtomicReference(0L)
    var second by mutableStateOf(false)

    @Volatile var density: Float = 1f

    /** Where Compose last saw the pointer, in window pixels: lets a driver find the window (Wayland). */
    @Volatile var pointer: Pair<Int, Int>? = null

    /** Files the Compose drag source offers; the source and the Compose drop target exist only while set. */
    var dragFiles by mutableStateOf<List<File>?>(null)

    /** Centres of the Compose drag source and drop target in window pixels, from layout. */
    @Volatile var dragSource: Pair<Int, Int>? = null

    @Volatile var dropTarget: Pair<Int, Int>? = null

    /** Paths of every drop the Compose drop target accepted, in order. */
    val composeDrops: MutableList<List<String>> = java.util.Collections.synchronizedList(mutableListOf())

    @Volatile var rootX: Int = 0

    @Volatile var rootY: Int = 0

    fun add(slot: Slot): Slot {
        onMain { slots += slot }
        return slot
    }

    fun remove(slot: Slot) {
        onMain { slots.remove(slot) }
    }

    fun ready(
        slot: Slot,
        timeoutMs: Long = 15_000,
    ): Boolean =
        waitFor(timeoutMs) {
            slot.backend != null && slot.state.loadingState is LoadingState.Finished
        }

    /** Runs [script] through the public API and returns its JSON result, or null on timeout. */
    fun js(
        slot: Slot,
        script: String,
        timeoutMs: Long = 10_000,
    ): String? {
        val latch = CountDownLatch(1)
        val out = AtomicReference<String?>()
        onMain {
            val wv = slot.state.webView
            if (wv == null) {
                latch.countDown()
            } else {
                wv.evaluateJavaScript(script) {
                    out.set(it)
                    latch.countDown()
                }
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return out.get()
    }

    fun jsString(
        slot: Slot,
        script: String,
    ): String? =
        js(slot, script)?.let { raw ->
            runCatching { Json.parseToJsonElement(raw).jsonPrimitive.content }.getOrNull()
        }
}

fun main(args: Array<String>) {
    val scenario = args[0]
    val seed = args.getOrNull(1)?.toLongOrNull() ?: 1L
    val iterations = args.getOrNull(2)?.toIntOrNull() ?: 30
    val random = Random(seed)
    val os: TortureOs =
        when (dev.nucleusframework.core.runtime.Platform.Current) {
            dev.nucleusframework.core.runtime.Platform.Windows -> WindowsTortureOs
            dev.nucleusframework.core.runtime.Platform.MacOS -> MacTortureOs
            dev.nucleusframework.core.runtime.Platform.Linux -> LinuxTortureOs
            else -> error("no torture driver for ${dev.nucleusframework.core.runtime.Platform.Current}")
        }
    val h = Harness(os)

    Thread({
        try {
            check(waitFor(20_000) { h.window.get() != 0L }, "the Tao window came up")
            os.prepare(h)
            run(scenario, h, random, iterations)
        } catch (t: Throwable) {
            check(false, "driver threw ${t.stackTraceToString().lines().take(12).joinToString(" | ")}")
        }
        println("DONE failures=${failures.get()}")
        System.out.flush()
        // These end with the application exiting on its own; the test checks it does.
        if (scenario !in setOf("exit-live", "exit-focused")) Runtime.getRuntime().halt(failures.get())
    }, "webview-torture").apply {
        isDaemon = true
        start()
    }

    nucleusApplication(enableSingleInstance = false) {
        h.scope = this
        DecoratedWindow(
            onCloseRequest = ::exitApplication,
            title = "WebView torture",
            state =
                androidx.compose.ui.window
                    .rememberWindowState(size = DpSize(1000.dp, 760.dp)),
            alwaysOnTop = true,
        ) {
            val tao = LocalTaoWindow.current
            if (tao != null) h.window.set(windowId(tao))
            h.density = androidx.compose.ui.platform.LocalDensity.current.density
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0xFFEEEEEE))
                    .onGloballyPositioned {
                        val p = it.positionInWindow()
                        h.rootX = p.x.toInt()
                        h.rootY = p.y.toInt()
                    }.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                event.changes.firstOrNull()?.let {
                                    h.pointer = (h.rootX + it.position.x.toInt()) to (h.rootY + it.position.y.toInt())
                                }
                            }
                        }
                    },
            ) {
                // A Compose target outside every WebView: its clicks prove the window still
                // reaches Compose after WebViews come and go.
                Box(
                    Modifier
                        .offset(900.dp, 600.dp)
                        .size(80.dp)
                        .background(Color(0xFF1565C0))
                        .clickable { h.composeClicks.incrementAndGet() },
                )
                SlotsOf(h, 1)
                h.dragFiles?.let { DragAndDropFixtures(h, it) }
            }
        }
        if (h.second) {
            DecoratedWindow(
                onCloseRequest = { h.second = false },
                title = "WebView torture 2",
                state =
                    androidx.compose.ui.window
                        .rememberWindowState(size = DpSize(700.dp, 500.dp)),
            ) {
                val tao = LocalTaoWindow.current
                if (tao != null) h.window2.set(windowId(tao))
                Box(Modifier.fillMaxSize().background(Color(0xFFDDDDDD))) { SlotsOf(h, 2) }
            }
        }
    }
    exitProcess(failures.get())
}

/**
 * A Compose drag source offering [files] (a real OS drag session once dragged) and a Compose
 * drop target, both below the WebView slots, for the drag-and-drop scenarios.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@androidx.compose.runtime.Composable
private fun DragAndDropFixtures(
    h: Harness,
    files: List<File>,
) {
    fun center(it: androidx.compose.ui.layout.LayoutCoordinates): Pair<Int, Int> {
        val p = it.positionInWindow()
        return (p.x + it.size.width / 2).toInt() to (p.y + it.size.height / 2).toInt()
    }
    Box(
        Modifier
            .offset(20.dp, 600.dp)
            .size(140.dp, 100.dp)
            .background(Color(0xFF2E7D32))
            .onGloballyPositioned { h.dragSource = center(it) }
            .dragAndDropSource(
                transferData = {
                    DragAndDropTransferData(
                        transferable = DragAndDropTransferable(FileTransferable(files)),
                        supportedActions = listOf(DragAndDropTransferAction.Copy),
                    )
                },
            ),
    )
    val target =
        remember(h) {
            object : DragAndDropTarget {
                override fun onDrop(event: DragAndDropEvent): Boolean {
                    h.composeDrops += event.taoPayload?.files.orEmpty()
                    return true
                }
            }
        }
    Box(
        Modifier
            .offset(600.dp, 600.dp)
            .size(200.dp, 100.dp)
            .background(Color(0xFF6A1B9A))
            .onGloballyPositioned { h.dropTarget = center(it) }
            .dragAndDropTarget(shouldStartDragAndDrop = { true }, target = target),
    )
}

private class FileTransferable(
    private val files: List<File>,
) : Transferable {
    override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.javaFileListFlavor)

    override fun isDataFlavorSupported(flavor: DataFlavor?): Boolean = flavor == DataFlavor.javaFileListFlavor

    override fun getTransferData(flavor: DataFlavor?): Any =
        if (flavor == DataFlavor.javaFileListFlavor) files else throw UnsupportedFlavorException(flavor)
}

/** The native handle where there is one (HWND, NSView); Linux has none: any non-zero identity. */
private fun windowId(tao: dev.nucleusframework.window.tao.TaoWindow): Long =
    tao.nativeHandle.takeIf { it != 0L } ?: tao.x11WindowId ?: (System.identityHashCode(tao).toLong() or 1L)

@androidx.compose.runtime.Composable
private fun SlotsOf(
    h: Harness,
    window: Int,
) {
    for (slot in h.slots.filter { it.window == window && it.shown }) {
        key(slot.id) {
            if (slot.alt) {
                Box { SlotWebView(slot) }
            } else {
                SlotWebView(slot)
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun SlotWebView(slot: Slot) {
    val factory = slot.factory
    if (factory != null) {
        CompositionLocalProvider(LocalWebViewFactory provides factory) { SlotWebViewOf(slot) }
    } else {
        SlotWebViewOf(slot)
    }
}

@androidx.compose.runtime.Composable
private fun SlotWebViewOf(slot: Slot) {
    WebView(
        state = slot.state,
        webViewJsBridge = slot.bridge,
        navigator =
            dev.nucleusframework.webview.web
                .rememberWebViewNavigator(requestInterceptor = slot.interceptor),
        modifier =
            Modifier
                .offset(slot.x.dp, slot.y.dp)
                .size(slot.w.dp, slot.h.dp)
                .onGloballyPositioned {
                    val p = it.positionInWindow()
                    slot.windowX = p.x.toInt()
                    slot.windowY = p.y.toInt()
                },
    ) {
        if (slot.overlay) {
            Box(
                Modifier
                    .size(60.dp)
                    .background(Color(0xFFFF6F00))
                    .clickable { slot.overlayClicks.incrementAndGet() },
            )
        }
    }
}

internal fun composeTargetCenter(h: Harness): Pair<Int, Int> {
    // The window content starts below the decorated title bar; the target sits at
    // (900dp, 600dp) inside the content box, read back through a probe slot would be
    // overkill: Compose reports the title bar as part of the window, so offset by it.
    val d = h.density
    return ((940 * d).toInt()) to ((640 * d).toInt() + titleBarPx(h))
}

/** Height of the Compose title bar, measured from the first slot's reported position. */
private var titleBarCache = -1

private fun titleBarPx(h: Harness): Int {
    if (titleBarCache >= 0) return titleBarCache
    val probe = h.add(Slot(9_999, page(9_999, "#fff"), 0, 0, 10, 10))
    waitFor(10_000) { probe.windowY >= 0 }
    titleBarCache = probe.windowY
    h.remove(probe)
    return titleBarCache
}

internal fun clickSlot(
    h: Harness,
    slot: Slot,
) {
    val d = h.density
    val x = slot.windowX + (slot.w * d / 2).toInt()
    val y = slot.windowY + (slot.h * d / 2).toInt()
    h.os.click(h.window.get(), x, y)
}

internal fun clicksOf(
    h: Harness,
    slot: Slot,
): Int = h.js(slot, "window.__clicks||0")?.toIntOrNull() ?: -1

/** The scenarios every OS runs, by name; [TortureOs.scenarios] adds the OS's own. */
private val sharedScenarios: Map<String, (Harness, Random, Int) -> Unit> =
    mapOf(
        "js-roundtrip" to { h, r, _ -> jsRoundtrip(h, r) },
        "ipc" to { h, _, _ -> ipc(h) },
        "lifecycle" to { h, r, n -> lifecycle(h, r, n) },
        "multi" to { h, _, _ -> multi(h) },
        "threads" to { h, r, _ -> threads(h, r) },
        "nav-storm" to { h, r, _ -> navStorm(h, r) },
        "cookies" to { h, _, _ -> cookies(h) },
        "screenshot" to { h, _, _ -> screenshot(h) },
        "recreate" to { h, _, _ -> recreate(h) },
        "resize" to { h, r, _ -> resize(h, r) },
        "exit-live" to { h, _, _ -> exitLive(h) },
        "js-bridge" to { h, _, _ -> jsBridge(h) },
        "hash-bridge" to { h, _, _ -> hashBridge(h) },
        "reentrancy" to { h, _, _ -> reentrancy(h) },
        "big-html" to { h, _, _ -> bigHtml(h) },
        "window-close" to { h, r, _ -> windowClose(h, r) },
        "interceptor" to { h, _, _ -> interceptor(h) },
        "rehost" to { h, _, _ -> rehost(h) },
        "factory-keep-alive" to { h, _, _ -> factoryKeepAlive(h) },
    )

private fun run(
    scenario: String,
    h: Harness,
    random: Random,
    iterations: Int,
) {
    val body = h.os.scenarios[scenario] ?: sharedScenarios[scenario]
    if (body == null) check(false, "unknown scenario $scenario") else body(h, random, iterations)
}

private fun jsRoundtrip(
    h: Harness,
    random: Random,
) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 600, 400))
    check(h.ready(slot), "WebView finished loading")
    for (s in HOSTILE) {
        val got = h.jsString(slot, "(${jsString(s)})")
        val label = s.take(24).replace("\u0000", "\\0").replace("\n", "\\n")
        check(
            got == h.os.engineString(s),
            "evaluateJavaScript returns '$label' (len ${s.length}) intact, got len ${got?.length}",
        )
    }
    // Many in flight at once: every callback must get its own script's result, once.
    val n = 300
    val results = arrayOfNulls<String>(n)
    val calls = IntArray(n)
    val latch = CountDownLatch(n)
    onMain {
        val wv = slot.state.webView!!
        for (i in 0 until n) {
            val spin = random.nextInt(0, 3)
            wv.evaluateJavaScript("(function(){var t=Date.now();while(Date.now()-t<$spin){}return $i})()") {
                synchronized(calls) {
                    calls[i]++
                    results[i] = it
                }
                latch.countDown()
            }
        }
    }
    check(latch.await(30, TimeUnit.SECONDS), "all $n in-flight evaluateJavaScript callbacks ran")
    val wrong = (0 until n).count { results[it] != "$it" }
    check(wrong == 0, "every in-flight callback got its own result ($wrong mismatched)")
    check(calls.all { it == 1 }, "every in-flight callback ran exactly once")
    // A script that throws must still answer, once.
    val thrown = h.js(slot, "throw new Error('boom')")
    check(thrown != null, "a throwing script still calls back (got $thrown)")
}

private fun ipc(h: Harness) {
    val payloads = HOSTILE
    // Every non-ASCII unit escaped: the page source stays ASCII, so what is checked is the
    // IPC path, not how the engine decodes HTML (a lone surrogate cannot survive that).
    val literals = payloads.joinToString(",") { asciiJsString(it) }
    val sender =
        "<script>window.__send=function(){var p=[$literals];" +
            "for(var i=0;i<p.length;i++){window.ipc.postMessage(p[i]);}}</script>"
    val slot = h.add(Slot(1, page(1, "#fafafa", sender), 10, 10, 600, 400))
    check(h.ready(slot), "WebView finished loading")
    // Finished must mean the page is there: it was once reported before the page existed.
    check(h.jsString(slot, "typeof window.__send") == "function", "Finished means the page's own scripts ran")
    val received = mutableListOf<String>()
    h.js(slot, "window.__send()")
    waitFor(10_000) {
        received += onMain { slot.backend?.drainIpcMessages().orEmpty() }
        received.size >= payloads.size
    }
    check(received.size == payloads.size, "received ${received.size}/${payloads.size} IPC messages")
    payloads.forEachIndexed { i, p ->
        val label = p.take(24).replace("\u0000", "\\0").replace("\n", "\\n")
        check(
            received.getOrNull(i) == h.os.engineString(p),
            "IPC message $i '$label' (len ${p.length}) intact, got len ${received.getOrNull(i)?.length}",
        )
    }
}

private fun lifecycle(
    h: Harness,
    random: Random,
    iterations: Int,
) {
    // Warm up one instance so the browser process and its handles exist in the baseline.
    val warm = h.add(Slot(1, page(1, "#fff"), 0, 0, 200, 200))
    check(h.ready(warm), "warm-up WebView loaded")
    h.remove(warm)
    Thread.sleep(1500)
    val base = h.os.resources()
    val baseProcs = h.os.engineProcesses()
    log("baseline $base procs=$baseProcs")

    val pendingCalls = AtomicInteger()
    val callbackRuns = AtomicInteger()
    val doubleRuns = AtomicInteger()
    var nextId = 100
    repeat(iterations) { round ->
        val count = random.nextInt(1, 4)
        val live =
            List(count) {
                val id = nextId++
                h.add(Slot(id, page(id, "#ffe"), random.nextInt(0, 500), random.nextInt(0, 300), 300, 200))
            }
        // Remove at a random point of the lifecycle: before the backend exists, mid-load,
        // with scripts in flight, or once loaded.
        Thread.sleep(random.nextLong(0, 600))
        for (slot in live) {
            val inFlight = random.nextInt(0, 5)
            onMain {
                val wv = slot.state.webView ?: return@onMain
                repeat(inFlight) {
                    pendingCalls.incrementAndGet()
                    val ran =
                        java.util.concurrent.atomic
                            .AtomicBoolean()
                    wv.evaluateJavaScript("1+1") {
                        if (!ran.compareAndSet(false, true)) doubleRuns.incrementAndGet()
                        callbackRuns.incrementAndGet()
                    }
                }
            }
            if (random.nextBoolean()) h.remove(slot)
        }
        Thread.sleep(random.nextLong(0, 300))
        live.forEach { h.remove(it) }
        if (round % 10 == 9) log("round ${round + 1}: ${h.os.resources()} procs=${h.os.engineProcesses()}")
    }
    check(
        waitFor(10_000) { callbackRuns.get() == pendingCalls.get() },
        "every evaluateJavaScript callback ran (${callbackRuns.get()}/${pendingCalls.get()})",
    )
    check(doubleRuns.get() == 0, "no evaluateJavaScript callback ran twice (${doubleRuns.get()})")
    Thread.sleep(3000)
    val after = h.os.resources()
    val procs = h.os.engineProcesses()
    log("after $after procs=$procs")
    val created = nextId - 100
    for ((what, slack) in h.os.resourceSlack) {
        val before = base.getValue(what)
        val now = after.getValue(what)
        val allowed = slack + created * (h.os.resourceSlackPerView[what] ?: 0)
        check(
            now - before < allowed,
            "$what bounded after $iterations rounds, $created WebViews ($before -> $now, < +$allowed)",
        )
    }
    check(procs <= baseProcs + 2, "engine processes bounded ($baseProcs -> $procs)")
    // The window still answers Compose clicks once every WebView is gone.
    val (cx, cy) = composeTargetCenter(h)
    Thread.sleep(800)
    val before = h.composeClicks.get()
    h.os.click(h.window.get(), cx, cy)
    check(waitFor(3000) { h.composeClicks.get() > before }, "Compose still gets clicks after the churn (at $cx,$cy)")
}

private fun multi(h: Harness) {
    val a = h.add(Slot(1, page(1, "#c62828"), 10, 10, 400, 300))
    val b = h.add(Slot(2, page(2, "#2e7d32"), 450, 10, 400, 300))
    check(h.ready(a), "first WebView loaded")
    check(h.ready(b), "second WebView in the same window loaded")
    val titleA = h.jsString(a, "document.title")
    val titleB = h.jsString(b, "document.title")
    check(titleA == "T1", "first WebView shows its own page ($titleA)")
    check(titleB == "T2", "second WebView shows its own page ($titleB)")
    Thread.sleep(500)
    clickSlot(h, b)
    check(waitFor(3000) { clicksOf(h, b) == 1 }, "a click on the second WebView reaches it (${clicksOf(h, b)})")
    check(clicksOf(h, a) == 0, "and not the first (${clicksOf(h, a)})")
    clickSlot(h, a)
    check(waitFor(3000) { clicksOf(h, a) == 1 }, "a click on the first WebView reaches it")
    check(clicksOf(h, b) == 1, "and not the second")
    // Overlap: the later WebView is on top, so it gets the click.
    onMain {
        b.x = 200
        b.y = 100
    }
    Thread.sleep(600)
    val d = h.density
    val x = b.windowX + (50 * d).toInt()
    val y = b.windowY + (50 * d).toInt()
    h.os.click(h.window.get(), x, y)
    check(waitFor(3000) { clicksOf(h, b) == 2 }, "an overlapped click goes to the WebView on top")
    check(clicksOf(h, a) == 1, "not to the one below")
    // Remove the first one: the second keeps working, and stays the same WebView.
    val bBefore = b.backend
    h.remove(a)
    Thread.sleep(500)
    check(b.backend === bBefore, "removing the first WebView leaves the second one alive (same backend)")
    clickSlot(h, b)
    check(waitFor(3000) { clicksOf(h, b) == 3 }, "the second WebView still gets clicks after the first is removed")
}

private fun threads(
    h: Harness,
    random: Random,
) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 600, 400))
    check(h.ready(slot), "WebView finished loading")
    val wv = slot.state.webView!!
    // From plain threads: evaluateJavaScript and navigation must not crash or wedge.
    val n = 40
    val ok = AtomicInteger()
    val latch = CountDownLatch(n)
    val workers =
        List(4) { w ->
            Thread {
                repeat(n / 4) { i ->
                    val v = w * 1000 + i
                    wv.evaluateJavaScript("$v") {
                        if (it == "$v") ok.incrementAndGet()
                        latch.countDown()
                    }
                    Thread.sleep(random.nextLong(0, 20))
                }
            }.apply { start() }
        }
    workers.forEach { it.join() }
    check(latch.await(20, TimeUnit.SECONDS), "every off-thread evaluateJavaScript called back")
    check(ok.get() == n, "every off-thread evaluateJavaScript got its own result (${ok.get()}/$n)")
    Thread { wv.loadUrl("data:text/html,<title>offthread</title>") }.apply {
        start()
        join()
    }
    check(
        waitFor(10_000) { h.jsString(slot, "document.title") == "offthread" },
        "loadUrl from another thread navigates",
    )
    val cookieDone =
        runBlocking {
            withTimeoutOrNull(10_000) {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    slot.state.cookieManager.setCookie(
                        "https://example.test/",
                        Cookie("k", "v", domain = "example.test"),
                    )
                    slot.state.cookieManager.getCookies("https://example.test/")
                }
            }
        }
    check(
        cookieDone?.any { it.name == "k" && it.value == "v" } == true,
        "cookies from a background coroutine round-trip",
    )
}

private fun navStorm(
    h: Harness,
    random: Random,
) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 600, 400))
    check(h.ready(slot), "WebView finished loading")
    val last = 120
    for (i in 1..last) {
        onMain {
            slot.state.content =
                WebContent.Data(page(1000 + i, "#fff").replace("<title>T${1000 + i}", "<title>N$i"))
        }
        if (random.nextInt(4) == 0) Thread.sleep(random.nextLong(0, 40))
    }
    check(waitFor(15_000) { h.jsString(slot, "document.title") == "N$last" }, "the last of $last navigations wins")
    check(
        waitFor(10_000) { slot.state.loadingState is LoadingState.Finished },
        "loading state settles on Finished (${slot.state.loadingState})",
    )
    check(waitFor(5000) { slot.state.pageTitle == "N$last" }, "pageTitle follows (${slot.state.pageTitle})")
    // A navigation listener that throws must not wedge navigation.
    onMain { slot.backend!!.addNavigateListener { error("listener boom") } }
    onMain { slot.state.webView!!.loadUrl("https://example.invalid/after-throw") }
    check(
        waitFor(15_000) { slot.state.loadingState is LoadingState.Finished },
        "a throwing navigation listener does not wedge loading",
    )
}

private fun cookies(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 300, 200))
    check(h.ready(slot), "WebView finished loading")
    val cm = slot.state.cookieManager
    val url = "https://cookies.example.test/"
    val values = List(40) { i -> "c$i" to "v$i-\u00E9\u05D0" }
    val got =
        runBlocking {
            withTimeoutOrNull(20_000) {
                kotlinx.coroutines.coroutineScope {
                    cm.removeAllCookies()
                    val jobs =
                        values.map { (k, v) ->
                            async(Dispatchers.Default) {
                                cm.setCookie(url, Cookie(k, v, domain = "cookies.example.test", path = "/"))
                            }
                        }
                    jobs.forEach { it.await() }
                    // Parallel reads: each must get the full jar, not another request's answer.
                    List(8) { async(Dispatchers.Default) { cm.getCookies(url) } }.map { it.await() }
                }
            }
        }
    check(got != null, "cookie operations completed")
    got ?: return
    got.forEachIndexed { i, jar ->
        val map = jar.associate { it.name to it.value }
        val missing = values.count { (k, v) -> map[k] != v }
        check(missing == 0, "parallel getCookies #$i sees all ${values.size} cookies ($missing missing or altered)")
    }
    val cleared =
        runBlocking {
            withTimeoutOrNull(10_000) {
                cm.removeAllCookies()
                cm.getCookies(url)
            }
        }
    check(cleared?.isEmpty() == true, "removeAllCookies empties the jar (${cleared?.size})")
}

private fun screenshot(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#3949ab"), 10, 10, 320, 240))
    check(h.ready(slot), "WebView finished loading")
    Thread.sleep(500)
    val shots =
        runBlocking {
            withTimeoutOrNull(20_000) {
                List(12) {
                    async(Dispatchers.Main) { slot.state.webView!!.captureScreenshotOrNull() }
                }.map { it.await() }
            }
        }
    check(shots != null, "12 concurrent captures completed")
    shots ?: return
    shots.forEachIndexed { i, bytes ->
        val img =
            bytes?.let {
                runCatching {
                    org.jetbrains.skia.Image
                        .makeFromEncoded(it)
                }.getOrNull()
            }
        val expectedW = (320 * h.density).toInt()
        check(
            img != null && kotlin.math.abs(img.width - expectedW) <= 2,
            "capture #$i decodes at the WebView size (${img?.width}x${img?.height}, want ~$expectedW)",
        )
    }
}

private fun recreate(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 500, 300))
    check(h.ready(slot), "first WebView loaded")
    check(
        h.js(slot, "window.innerWidth") == "500",
        "first WebView is 500 CSS px wide (${h.js(slot, "window.innerWidth")})",
    )
    // A new state for the same composable call site makes a new backend.
    val old = slot.backend
    onMain { slot.state = WebViewState(WebContent.Data(page(2, "#e3f2fd"))) }
    check(waitFor(15_000) { slot.backend != null && slot.backend !== old }, "a new state creates a new WebView")
    check(h.ready(slot), "the new WebView loaded")
    Thread.sleep(500)
    check(h.jsString(slot, "document.title") == "T2", "the new WebView shows the new page")
    val w = h.js(slot, "window.innerWidth")
    check(w == "500", "the new WebView is laid out in its slot (innerWidth=$w, want 500)")
    onMain { slot.w = 420 }
    Thread.sleep(600)
    check(
        waitFor(3000) {
            h.js(slot, "window.innerWidth") == "420"
        },
        "the new WebView follows a resize (${h.js(slot, "window.innerWidth")})",
    )
}

private fun resize(
    h: Harness,
    random: Random,
) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 500, 300))
    check(h.ready(slot), "WebView finished loading")
    repeat(40) {
        onMain {
            slot.w = random.nextInt(1, 900)
            slot.h = random.nextInt(1, 600)
            slot.x = random.nextInt(0, 80)
            slot.y = random.nextInt(0, 80)
        }
        Thread.sleep(random.nextLong(0, 50))
    }
    onMain {
        slot.w = 640
        slot.h = 360
    }
    check(
        waitFor(3000) { h.js(slot, "window.innerWidth + 'x' + window.innerHeight") == "\"640x360\"" },
        "after 40 random resizes the page sees 640x360 (${h.js(slot, "window.innerWidth + 'x' + window.innerHeight")})",
    )
    Thread.sleep(300)
    clickSlot(h, slot)
    check(waitFor(3000) { clicksOf(h, slot) == 1 }, "a click lands in the resized WebView")
}

private fun exitLive(h: Harness) {
    val a = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300))
    val b = h.add(Slot(2, page(2, "#fafafa"), 450, 10, 400, 300))
    check(h.ready(a) && h.ready(b), "two WebViews loaded")
    onMain {
        a.state.webView!!.evaluateJavaScript("1") {}
        b.state.webView!!.evaluateJavaScript("2") {}
    }
    check(h.os.engineProcesses() > 0, "engine processes are running")
    println("DONE failures=${failures.get()}")
    System.out.flush()
    // The test checks the JVM exits on its own and leaves no WebView2 process behind.
    onMain { h.scope.exitApplication() }
}

private class Echo : dev.nucleusframework.webview.jsbridge.IJsMessageHandler {
    val calls = AtomicInteger()

    override fun methodName(): String = "echo"

    override fun handle(
        message: dev.nucleusframework.webview.jsbridge.JsMessage,
        navigator: dev.nucleusframework.webview.web.WebViewNavigator?,
        callback: (String) -> Unit,
    ) {
        calls.incrementAndGet()
        callback(message.params)
    }
}

private class Boom : dev.nucleusframework.webview.jsbridge.IJsMessageHandler {
    val calls = AtomicInteger()

    override fun methodName(): String = "boom"

    override fun handle(
        message: dev.nucleusframework.webview.jsbridge.JsMessage,
        navigator: dev.nucleusframework.webview.web.WebViewNavigator?,
        callback: (String) -> Unit,
    ) {
        calls.incrementAndGet()
        error("handler boom")
    }
}

private fun label(s: String): String = s.take(24).replace("\u0000", "\\0").replace("\n", "\\n")

private fun jsBridge(h: Harness) {
    val bridge = WebViewJsBridge()
    val echo = Echo()
    val boom = Boom()
    bridge.register(echo)
    bridge.register(boom)
    val slot =
        h.add(
            Slot(1, page(1, "#fafafa", "<script>window.__got={};</script>"), 10, 10, 500, 300, bridge = bridge),
        )
    check(h.ready(slot), "WebView finished loading")
    check(h.jsString(slot, "typeof window.kmpJsBridge") == "object", "the bridge object exists at document start")
    HOSTILE.forEachIndexed { i, s ->
        h.js(slot, "window.kmpJsBridge.callNative('echo', ${jsString(s)}, function(d){ window.__got[$i]=d; })")
    }
    check(
        waitFor(10_000) {
            echo.calls.get() == HOSTILE.size
        },
        "the handler saw every call (${echo.calls.get()}/${HOSTILE.size})",
    )
    HOSTILE.forEachIndexed { i, s ->
        val ok = waitFor(5000) { h.jsString(slot, "window.__got[$i]") == h.os.engineString(s) }
        check(ok, "bridge round trip '${label(s)}' (len ${s.length}) intact")
    }
    // A handler that throws must not take the app (or the bridge) down.
    h.js(slot, "window.kmpJsBridge.callNative('boom', '{}', function(d){})")
    check(waitFor(5000) { boom.calls.get() == 1 }, "the throwing handler ran")
    Thread.sleep(500)
    h.js(slot, "window.kmpJsBridge.callNative('echo', 'after', function(d){ window.__after=d; })")
    check(
        waitFor(5000) { h.jsString(slot, "window.__after") == "after" },
        "the bridge still works after a handler threw",
    )
    // A new document gets the bridge again before its first script.
    onMain {
        slot.state.content =
            WebContent.Data(page(2, "#fff", "<script>window.__early=typeof window.kmpJsBridge;</script>"))
    }
    check(waitFor(10_000) { h.jsString(slot, "document.title") == "T2" }, "navigated to a second document")
    check(h.jsString(slot, "window.__early") == "object", "the bridge exists before the second document's first script")
}

private fun reentrancy(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(slot), "WebView finished loading")
    // A callback that removes its own WebView, then a pile of calls on the dying view.
    val answered = AtomicInteger()
    val latch = CountDownLatch(21)
    onMain {
        val wv = slot.state.webView!!
        wv.evaluateJavaScript("1") {
            h.slots.remove(slot)
            answered.incrementAndGet()
            latch.countDown()
        }
        repeat(20) {
            wv.evaluateJavaScript("2") {
                answered.incrementAndGet()
                latch.countDown()
            }
        }
    }
    check(
        latch.await(10, TimeUnit.SECONDS),
        "every call on a WebView removed from its own callback is answered (${answered.get()}/21)",
    )
    // A navigation listener that releases the WebView mid-navigation.
    val other = h.add(Slot(2, page(2, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(other), "second WebView loaded")
    onMain {
        other.backend!!.addNavigateListener {
            h.slots.remove(other)
            true
        }
        other.state.webView!!.loadUrl("https://example.invalid/reentrant")
    }
    check(waitFor(5000) { other !in h.slots }, "the listener removed its WebView")
    Thread.sleep(1000)
    val third = h.add(Slot(3, page(3, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(third), "a WebView created afterwards still works")
    check(h.jsString(third, "document.title") == "T3", "and shows its page")
}

private fun bigHtml(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(slot), "WebView finished loading")
    for (size in listOf(500_000, 1_500_000, 3_000_000)) {
        val filler = "<!--" + "a".repeat(size) + "-->"
        onMain {
            slot.state.content =
                WebContent.Data("<html><head><title>BIG$size</title></head><body>$filler<p id=t>ok</p></body></html>")
        }
        check(
            waitFor(20_000) { h.jsString(slot, "document.title") == "BIG$size" },
            "a ${size / 1000} kB page loads (title=${h.jsString(slot, "document.title")})",
        )
    }
}

private fun windowClose(
    h: Harness,
    random: Random,
) {
    repeat(4) { round ->
        onMain { h.second = true }
        check(waitFor(10_000) { h.window2.get() != 0L }, "round $round: second window up")
        val slots = List(3) { h.add(Slot(100 + round * 10 + it, page(it, "#fff"), it * 200, 0, 180, 150, window = 2)) }
        Thread.sleep(random.nextLong(0, 1500))
        val answered = AtomicInteger()
        val issued = AtomicInteger()
        onMain {
            for (s in slots) {
                val wv = s.state.webView ?: continue
                repeat(5) {
                    issued.incrementAndGet()
                    wv.evaluateJavaScript("1") { answered.incrementAndGet() }
                }
            }
        }
        // The window goes with its WebViews still in it.
        onMain {
            h.second = false
            h.window2.set(0L)
        }
        check(
            waitFor(10_000) { answered.get() == issued.get() },
            "round $round: every call answered after the window closed (${answered.get()}/${issued.get()})",
        )
        onMain { slots.forEach { h.slots.remove(it) } }
    }
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 300, 200))
    check(h.ready(slot), "the main window still hosts a WebView afterwards")
}

private fun interceptor(h: Harness) {
    val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
    val rule =
        object : dev.nucleusframework.webview.request.RequestInterceptor {
            override fun onInterceptUrlRequest(
                request: dev.nucleusframework.webview.request.WebRequest,
                navigator: dev.nucleusframework.webview.web.WebViewNavigator,
            ): dev.nucleusframework.webview.request.WebRequestInterceptResult {
                seen += request.url
                return when {
                    "blocked" in request.url -> dev.nucleusframework.webview.request.WebRequestInterceptResult.Reject
                    "redirect" in request.url ->
                        dev.nucleusframework.webview.request.WebRequestInterceptResult.Modify(
                            dev.nucleusframework.webview.request.WebRequest(
                                url = "data:text/html,<title>redirected</title>",
                            ),
                        )
                    else -> dev.nucleusframework.webview.request.WebRequestInterceptResult.Allow
                }
            }
        }
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300, interceptor = rule))
    check(h.ready(slot), "WebView finished loading")
    onMain { slot.state.webView!!.loadUrl("https://blocked.example.invalid/") }
    Thread.sleep(1500)
    check(seen.any { "blocked" in it }, "the interceptor saw the navigation")
    check(
        h.jsString(slot, "document.title") == "T1",
        "a rejected navigation leaves the page alone (${h.jsString(slot, "document.title")})",
    )
    check(
        waitFor(5000) {
            slot.state.loadingState is LoadingState.Finished
        },
        "and loading is not stuck (${slot.state.loadingState})",
    )
    onMain { slot.state.webView!!.loadUrl("https://redirect.example.invalid/") }
    check(
        waitFor(10_000) {
            h.jsString(slot, "document.title") == "redirected"
        },
        "a modified navigation goes to the new URL",
    )
}

private fun rehost(h: Harness) {
    // A WebView whose composition group is recreated in one frame (it changes parent): the
    // new composition must own a live WebView, laid out, not the one the old group disposes.
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(slot), "WebView finished loading")
    val baseProcs = h.os.engineProcesses()
    repeat(8) { round ->
        val before = slot.backend
        onMain { slot.alt = !slot.alt }
        check(
            waitFor(10_000) {
                slot.backend != null && slot.backend !== before
            },
            "round $round: the moved WebView is a new one",
        )
        check(h.ready(slot), "round $round: and it loads")
        check(h.jsString(slot, "document.title") == "T1", "round $round: shows its page")
        check(
            waitFor(3000) {
                h.js(slot, "window.innerWidth") == "400"
            },
            "round $round: laid out in its slot (${h.js(slot, "window.innerWidth")})",
        )
    }
    Thread.sleep(500)
    clickSlot(h, slot)
    check(waitFor(3000) { clicksOf(h, slot) == 1 }, "the last one takes clicks")
    Thread.sleep(3000)
    check(
        waitFor(10_000) { h.os.engineProcesses() <= baseProcs + 2 },
        "the replaced WebViews are gone (${h.os.engineProcesses()} processes, was $baseProcs)",
    )
}

/** The JS bridge keeps answering after the page changes `location.hash` (ComposeNativeWebview#42). */
private fun hashBridge(h: Harness) {
    val bridge = WebViewJsBridge()
    val echo = Echo()
    bridge.register(echo)
    val slot =
        h.add(
            Slot(1, page(1, "#fafafa", "<script>window.__got={};</script>"), 10, 10, 400, 300, bridge = bridge),
        )
    check(h.ready(slot), "WebView finished loading")

    fun call(key: String) =
        h.js(
            slot,
            "window.kmpJsBridge.callNative('echo', ${jsString(key)}, function(d){ window.__got[${jsString(key)}]=d; })",
        )
    call("before")
    check(
        waitFor(5000) {
            h.jsString(slot, "window.__got['before']") == "before"
        },
        "the bridge answers before the hash changes",
    )
    for (i in 1..3) {
        h.js(slot, "location.hash = '#step$i'")
        check(waitFor(3000) { h.jsString(slot, "location.hash") == "#step$i" }, "location.hash changed to #step$i")
        Thread.sleep(400) // several polls of the loading state
        call("after$i")
        check(
            waitFor(5000) { h.jsString(slot, "window.__got['after$i']") == "after$i" },
            "the bridge still answers after hash change $i",
        )
    }
    check(
        slot.state.loadingState is LoadingState.Finished,
        "a hash change leaves the page Finished (${slot.state.loadingState})",
    )
}

/**
 * A WebView the app supplies through `LocalWebViewFactory` and keeps across navigation (#1033):
 * it is shown and takes clicks like any other, and coming back to its screen with a new state
 * hands back the same live WebView, on the same page (not reloaded), still laid out and clickable.
 */
private fun factoryKeepAlive(h: Harness) {
    val created = AtomicInteger()
    val kept = AtomicReference<NativeWebView?>()
    val factory: (WebViewFactoryParam) -> NativeWebView = { param ->
        kept.get() ?: defaultWebViewFactory(param).also {
            kept.set(it)
            created.incrementAndGet()
        }
    }
    val html = page(1, "#fafafa", "<script>window.__id = String(Math.random());</script>")
    val slot = h.add(Slot(1, html, 10, 10, 400, 300, factory = factory))
    check(h.ready(slot), "the supplied WebView finished loading")
    check(
        waitFor(3000) { h.js(slot, "window.innerWidth") == "400" },
        "the supplied WebView is laid out in its slot (${h.js(slot, "window.innerWidth")})",
    )
    Thread.sleep(500)
    clickSlot(h, slot)
    check(waitFor(3000) { clicksOf(h, slot) == 1 }, "the supplied WebView takes clicks (${clicksOf(h, slot)})")
    val id = h.jsString(slot, "window.__id")
    check(!id.isNullOrEmpty(), "the page has its id ($id)")

    repeat(3) { round ->
        onMain { slot.shown = false }
        check(waitFor(5000) { slot.state.webView == null }, "round $round: the WebView left the composition")
        Thread.sleep(300)
        check(kept.get()?.isReady() == true, "round $round: the app's WebView is not destroyed")
        // A new state per visit, as a navigation destination would have.
        onMain {
            slot.state = WebViewState(WebContent.Data(html))
            slot.shown = true
        }
        check(waitFor(10_000) { slot.backend === kept.get() }, "round $round: the factory's WebView is back")
        check(h.ready(slot), "round $round: the new state is Finished")
        check(h.jsString(slot, "window.__id") == id, "round $round: same page, not reloaded")
        check(slot.state.pageTitle == "T1", "round $round: the new state has the page title (${slot.state.pageTitle})")
        check(
            waitFor(3000) { h.js(slot, "window.innerWidth") == "400" },
            "round $round: laid out in its slot (${h.js(slot, "window.innerWidth")})",
        )
        Thread.sleep(500)
        clickSlot(h, slot)
        check(
            waitFor(3000) { clicksOf(h, slot) == round + 2 },
            "round $round: takes clicks (${clicksOf(h, slot)})",
        )
    }
    check(created.get() == 1, "one WebView created (${created.get()})")
    onMain { slot.shown = false }
    check(waitFor(5000) { slot.state.webView == null }, "the WebView left the composition")
    // The app owns the WebView it supplied: it destroys it when it drops it.
    onMain { kept.get()?.destroy() }
    check(kept.get()?.isReady() == false, "the app destroyed its WebView")
}
