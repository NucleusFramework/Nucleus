package dev.nucleusframework.webview.windows

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.NucleusApplicationScope
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.webview.cookie.Cookie
import dev.nucleusframework.webview.jsbridge.WebViewJsBridge
import dev.nucleusframework.webview.web.LoadingState
import dev.nucleusframework.webview.web.WebContent
import dev.nucleusframework.webview.web.WebView
import dev.nucleusframework.webview.web.WebViewState
import dev.nucleusframework.webview.web.windows.WindowsWebView2NativeWebView
import dev.nucleusframework.window.tao.LocalTaoWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.system.exitProcess

/**
 * Child JVM of [WindowsWebViewTortureTest]: a real `nucleusApplication` whose window hosts
 * WebView2 instances through the public `WebView` composable, driven from a side thread.
 * Every oracle is read back from the page itself (JavaScript), from WebView2 or from Win32,
 * never from the backend's own bookkeeping. Prints `CHECK ok|fail <what>` and `DONE`.
 *
 * Args: `<scenario> <seed> [iterations]`.
 */
private val failures = AtomicInteger()

private fun check(
    ok: Boolean,
    what: String,
) {
    if (!ok) failures.incrementAndGet()
    println("CHECK ${if (ok) "ok" else "fail"} $what")
    System.out.flush()
}

private fun log(what: String) {
    println("LOG $what")
    System.out.flush()
}

private fun waitFor(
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

private fun <T> onMain(block: suspend () -> T): T = runBlocking(Dispatchers.Main) { block() }

/** A profile path WebView2 cannot create (no such drive, characters Windows refuses). */
private const val BAD_PROFILE = """Q:\nope\<>|bad"""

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

private fun jsString(s: String): String = JsonPrimitive(s).toString()

/**
 * What Chromium hands back for [s]: it serializes strings through UTF-8, so a lone surrogate
 * becomes U+FFFD (a WebView2 limit, documented). Everything else must come back as sent.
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

private fun page(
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
) {
    var state by mutableStateOf(WebViewState(WebContent.Data(html)).also { settings(it.webSettings) })
    var x by mutableStateOf(x)
    var y by mutableStateOf(y)
    var w by mutableStateOf(w)
    var h by mutableStateOf(h)

    /** Flipping it moves the WebView under another parent, recreating its composition group. */
    var alt by mutableStateOf(false)

    /** Top-left of the slot in window pixels (Tao client area), from layout. */
    @Volatile var windowX: Int = -1

    @Volatile var windowY: Int = -1

    val backend: WindowsWebView2NativeWebView?
        get() = state.webView?.nativeWebView as? WindowsWebView2NativeWebView
}

internal class Harness {
    lateinit var scope: NucleusApplicationScope
    val slots = mutableStateListOf<Slot>()
    val composeClicks = AtomicInteger()
    val hwnd = AtomicReference(0L)
    val hwnd2 = AtomicReference(0L)
    var second by mutableStateOf(false)

    @Volatile var density: Float = 1f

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
    val h = Harness()

    Thread({
        try {
            check(waitFor(20_000) { h.hwnd.get() != 0L }, "the Tao window came up")
            run(scenario, h, random, iterations)
        } catch (t: Throwable) {
            check(false, "driver threw ${t.stackTraceToString().lines().take(12).joinToString(" | ")}")
        }
        println("DONE failures=${failures.get()}")
        System.out.flush()
        if (scenario != "exit-live") Runtime.getRuntime().halt(failures.get())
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
            if (tao != null) h.hwnd.set(tao.nativeHandle)
            h.density = androidx.compose.ui.platform.LocalDensity.current.density
            Box(Modifier.fillMaxSize().background(Color(0xFFEEEEEE))) {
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
                if (tao != null) h.hwnd2.set(tao.nativeHandle)
                Box(Modifier.fillMaxSize().background(Color(0xFFDDDDDD))) { SlotsOf(h, 2) }
            }
        }
    }
    exitProcess(failures.get())
}

@androidx.compose.runtime.Composable
private fun SlotsOf(
    h: Harness,
    window: Int,
) {
    for (slot in h.slots.filter { it.window == window }) {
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
    )
}

private fun composeTargetCenter(h: Harness): Pair<Int, Int> {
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

private fun clickSlot(
    h: Harness,
    slot: Slot,
) {
    val d = h.density
    val x = slot.windowX + (slot.w * d / 2).toInt()
    val y = slot.windowY + (slot.h * d / 2).toInt()
    Win32.click(h.hwnd.get(), x, y)
}

private fun clicksOf(
    h: Harness,
    slot: Slot,
): Int = h.js(slot, "window.__clicks||0")?.toIntOrNull() ?: -1

private fun run(
    scenario: String,
    h: Harness,
    random: Random,
    iterations: Int,
) {
    when (scenario) {
        "js-roundtrip" -> jsRoundtrip(h, random)
        "ipc" -> ipc(h)
        "lifecycle" -> lifecycle(h, random, iterations)
        "multi" -> multi(h)
        "threads" -> threads(h, random)
        "subclass" -> subclass(h)
        "nav-storm" -> navStorm(h, random)
        "cookies" -> cookies(h)
        "screenshot" -> screenshot(h)
        "recreate" -> recreate(h)
        "resize" -> resize(h, random)
        "exit-live" -> exitLive(h)
        "js-bridge" -> jsBridge(h)
        "reentrancy" -> reentrancy(h)
        "big-html" -> bigHtml(h)
        "data-dir" -> dataDir(h)
        "create-failure" -> createFailure(h)
        "window-close" -> windowClose(h, random)
        "interceptor" -> interceptor(h)
        "click-pending" -> clickPending(h)
        "rehost" -> rehost(h)
        else -> check(false, "unknown scenario $scenario")
    }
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
            got == wellFormed(s),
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
    val sender =
        "<script>window.__send=function(){var p=${Json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(
                kotlinx.serialization.json.JsonElement
                    .serializer(),
            ),
            payloads.map { JsonPrimitive(it) },
        ).replace("</", "<\\/")};for(var i=0;i<p.length;i++){window.ipc.postMessage(p[i]);}}</script>"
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
            received.getOrNull(i) == wellFormed(p),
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
    val baseHandles = Win32.handleCount()
    val baseGdi = Win32.gdiObjects()
    val baseUser = Win32.userObjects()
    val baseProcs = Win32.webViewProcesses()
    log("baseline handles=$baseHandles gdi=$baseGdi user=$baseUser procs=$baseProcs")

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
        if (round % 10 == 9) log("round ${round + 1}: handles=${Win32.handleCount()} procs=${Win32.webViewProcesses()}")
    }
    check(
        waitFor(10_000) { callbackRuns.get() == pendingCalls.get() },
        "every evaluateJavaScript callback ran (${callbackRuns.get()}/${pendingCalls.get()})",
    )
    check(doubleRuns.get() == 0, "no evaluateJavaScript callback ran twice (${doubleRuns.get()})")
    Thread.sleep(3000)
    val handles = Win32.handleCount()
    val gdi = Win32.gdiObjects()
    val user = Win32.userObjects()
    val procs = Win32.webViewProcesses()
    log("after handles=$handles gdi=$gdi user=$user procs=$procs")
    check(handles - baseHandles < 150, "handle count bounded after $iterations rounds ($baseHandles -> $handles)")
    check(gdi - baseGdi < 20, "GDI objects bounded ($baseGdi -> $gdi)")
    check(user - baseUser < 20, "USER objects bounded ($baseUser -> $user)")
    check(procs <= baseProcs + 2, "WebView2 processes bounded ($baseProcs -> $procs)")
    // The window still answers Compose clicks once every WebView is gone.
    val (cx, cy) = composeTargetCenter(h)
    Thread.sleep(800)
    val before = h.composeClicks.get()
    Win32.click(h.hwnd.get(), cx, cy)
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
    Win32.click(h.hwnd.get(), x, y)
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

private fun subclass(h: Harness) {
    // A third party subclasses the Tao window after the WebView did, then the WebView goes.
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(slot), "WebView finished loading")
    val hwnd = h.hwnd.get()
    val foreign = Win32.ForeignSubclass(hwnd)
    onMain { foreign.install() }
    h.remove(slot)
    Thread.sleep(800)
    val before = h.composeClicks.get()
    val (cx, cy) = composeTargetCenter(h)
    Win32.click(hwnd, cx, cy)
    check(
        waitFor(3000) {
            h.composeClicks.get() > before
        },
        "Compose gets clicks after the WebView left under a foreign subclass",
    )
    check(foreign.messages > 0, "the foreign subclass still sees messages")
    // A new WebView comes after the foreign subclass, then the foreign subclass goes first.
    val again = h.add(Slot(2, page(2, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(again), "a second WebView loads under the foreign subclass")
    onMain { foreign.uninstall() }
    Thread.sleep(300)
    clickSlot(h, again)
    check(waitFor(3000) { clicksOf(h, again) == 1 }, "the WebView still gets clicks once the foreign subclass is gone")
    h.remove(again)
    Thread.sleep(800)
    val before2 = h.composeClicks.get()
    Win32.click(hwnd, cx, cy)
    check(waitFor(3000) { h.composeClicks.get() > before2 }, "Compose gets clicks after every WebView is gone")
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
    check(Win32.webViewProcesses() > 0, "WebView2 processes are running")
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
        val ok = waitFor(5000) { h.jsString(slot, "window.__got[$i]") == wellFormed(s) }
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

private fun dataDir(h: Harness) {
    val beside = File(File(System.getProperty("java.home"), "bin"), "java.exe.WebView2")
    val existed = beside.exists()
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 300, 200))
    check(h.ready(slot), "WebView finished loading")
    check(existed || !beside.exists(), "no WebView2 profile is written next to java.exe ($beside)")
    val local = File(System.getenv("LOCALAPPDATA"))
    check(
        local.listFiles().orEmpty().any { File(it, "WebView2").isDirectory },
        "the default profile lives under %LOCALAPPDATA%\\<app>\\WebView2",
    )
    h.remove(slot)
    // Incognito: a throwaway profile, gone once its browser process exits.
    val tmp = File(System.getProperty("java.io.tmpdir"))
    val prefix = "nucleus-webview-incognito-"
    val before =
        tmp
            .listFiles { f -> f.name.startsWith(prefix) }
            .orEmpty()
            .map { it.name }
            .toSet()
    val incognito =
        h.add(
            Slot(2, page(2, "#fafafa"), 10, 10, 300, 200, settings = {
                it.desktopWebSettings.incognito =
                    true
            }),
        )
    check(h.ready(incognito), "incognito WebView loaded")
    val created = tmp.listFiles { f -> f.name.startsWith(prefix) && f.name !in before }.orEmpty()
    check(created.size == 1, "an incognito profile folder exists while the WebView lives (${created.size})")
    h.remove(incognito)
    check(waitFor(15_000) { created.none { it.exists() } }, "the incognito profile is deleted once the WebView is gone")
}

private fun createFailure(h: Harness) {
    // A profile path WebView2 cannot create: the view must stay empty, not crash the app.
    val bad =
        h.add(
            Slot(1, page(1, "#fafafa"), 10, 10, 300, 200, settings = {
                it.desktopWebSettings.dataDirectory =
                    "Q:\\nope\\<>|bad"
            }),
        )
    check(waitFor(10_000) { bad.state.webView != null }, "the failing WebView is composed")
    // WebView2 takes from ~12 s to over a minute to give up on such a profile; calls made
    // meanwhile wait for it.
    val answer = h.js(bad, "1+1", timeoutMs = 150_000)
    check(answer != null, "evaluateJavaScript on a failed WebView still answers (got $answer)")
    check(
        waitFor(10_000) {
            bad.state.errorsForCurrentRequest.isNotEmpty() &&
                bad.state.loadingState is LoadingState.Finished
        },
        "the failure is reported as an error and loading stops (${bad.state.loadingState}, ${bad.state.errorsForCurrentRequest.toList()})",
    )
    val good = h.add(Slot(2, page(2, "#fafafa"), 350, 10, 300, 200))
    check(h.ready(good), "a valid WebView next to the failed one loads")
    check(h.jsString(good, "document.title") == "T2", "and shows its page")
}

private fun windowClose(
    h: Harness,
    random: Random,
) {
    repeat(4) { round ->
        onMain { h.second = true }
        check(waitFor(10_000) { h.hwnd2.get() != 0L }, "round $round: second window up")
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
            h.hwnd2.set(0L)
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

private fun clickPending(h: Harness) {
    // Clicks on WebViews that are not up yet (still being created, or failed for good) must
    // not wedge the window: nothing consumes them on the WebView side.
    val failing =
        h.add(
            Slot(1, page(1, "#fafafa"), 10, 10, 300, 200, settings = {
                it.desktopWebSettings.dataDirectory =
                    BAD_PROFILE
            }),
        )
    val fresh = h.add(Slot(2, page(2, "#fafafa"), 350, 10, 300, 200))
    waitFor(3000) { failing.windowX >= 0 && fresh.windowX >= 0 }
    clickSlot(h, fresh)
    clickSlot(h, failing)
    Thread.sleep(1000)
    val (cx, cy) = composeTargetCenter(h)
    Thread.sleep(500)
    val before = h.composeClicks.get()
    Win32.click(h.hwnd.get(), cx, cy)
    check(
        waitFor(5000) {
            h.composeClicks.get() > before
        },
        "the window still answers after clicks on WebViews that are not up",
    )
    check(h.ready(fresh), "the WebView clicked while loading comes up")
    clickSlot(h, fresh)
    check(waitFor(3000) { clicksOf(h, fresh) >= 1 }, "and takes clicks once up")
}

private fun rehost(h: Harness) {
    // A WebView whose composition group is recreated in one frame (it changes parent): the
    // new composition must own a live WebView, laid out, not the one the old group disposes.
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(slot), "WebView finished loading")
    val baseProcs = Win32.webViewProcesses()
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
        Win32.webViewProcesses() <= baseProcs + 2,
        "the replaced WebViews are gone (${Win32.webViewProcesses()} processes, was $baseProcs)",
    )
}
