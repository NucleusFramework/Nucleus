package dev.nucleusframework.webview.windows

import dev.nucleusframework.webview.torture.Harness
import dev.nucleusframework.webview.torture.Slot
import dev.nucleusframework.webview.torture.TortureOs
import dev.nucleusframework.webview.torture.check
import dev.nucleusframework.webview.torture.clickSlot
import dev.nucleusframework.webview.torture.clicksOf
import dev.nucleusframework.webview.torture.composeTargetCenter
import dev.nucleusframework.webview.torture.loadError
import dev.nucleusframework.webview.torture.onMain
import dev.nucleusframework.webview.torture.page
import dev.nucleusframework.webview.torture.waitFor
import dev.nucleusframework.webview.torture.wellFormed
import dev.nucleusframework.webview.web.LoadingState
import java.io.File

/** A profile path WebView2 cannot create (no such drive, characters Windows refuses). */
private const val BAD_PROFILE = """Q:\nope\<>|bad"""

/** Win32 side of the torture: posted clicks, handle / GDI / USER counts, `msedgewebview2` processes. */
internal object WindowsTortureOs : TortureOs {
    override fun click(
        window: Long,
        x: Int,
        y: Int,
    ) = Win32.click(window, x, y)

    override fun engineProcesses(): Int = Win32.webViewProcesses()

    override fun resources(): Map<String, Int> =
        mapOf(
            "handles" to Win32.handleCount(),
            "GDI objects" to Win32.gdiObjects(),
            "USER objects" to Win32.userObjects(),
        )

    override val resourceSlack: Map<String, Int> = mapOf("handles" to 150, "GDI objects" to 20, "USER objects" to 20)

    // Chromium serializes strings through UTF-8: a lone surrogate comes back as U+FFFD.
    override fun engineString(s: String): String = wellFormed(s)

    override val scenarios: Map<String, (Harness, kotlin.random.Random, Int) -> Unit> =
        mapOf(
            "subclass" to { h, _, _ -> subclass(h) },
            "data-dir" to { h, _, _ -> dataDir(h) },
            "create-failure" to { h, _, _ -> createFailure(h) },
            "click-pending" to { h, _, _ -> clickPending(h) },
            "load-error" to { h, _, _ -> loadError(h) },
            "overlay" to { h, _, _ -> overlay(h) },
        )
}

/**
 * Compose content drawn over a WebView (the `WebView` content slot) takes its own clicks: the
 * host subclass fed every click inside the view's rect straight to WebView2, so the slot's
 * content never heard of them. Only NativeView's replay of what Compose leaves unconsumed
 * reaches the page.
 */
private fun overlay(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300, overlay = true))
    check(h.ready(slot), "WebView finished loading")
    Thread.sleep(500)
    val d = h.density
    val hwnd = h.window.get()
    repeat(3) { Win32.click(hwnd, slot.windowX + (30 * d).toInt(), slot.windowY + (30 * d).toInt()) }
    check(
        waitFor(3000) {
            slot.overlayClicks.get() == 3
        },
        "Compose takes every click on its content (${slot.overlayClicks.get()})",
    )
    Thread.sleep(500)
    check(clicksOf(h, slot) == 0, "and the page under it none (${clicksOf(h, slot)})")
    clickSlot(h, slot)
    check(
        waitFor(3000) { clicksOf(h, slot) == 1 },
        "a click beside the content reaches the page (${clicksOf(h, slot)})",
    )
    check(slot.overlayClicks.get() == 3, "and not the content (${slot.overlayClicks.get()})")
}

private fun subclass(h: Harness) {
    // A third party subclasses the Tao window after the WebView did, then the WebView goes.
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300))
    check(h.ready(slot), "WebView finished loading")
    val hwnd = h.window.get()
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
        "the failure is reported as an error and loading stops " +
            "(${bad.state.loadingState}, ${bad.state.errorsForCurrentRequest.toList()})",
    )
    val good = h.add(Slot(2, page(2, "#fafafa"), 350, 10, 300, 200))
    check(h.ready(good), "a valid WebView next to the failed one loads")
    check(h.jsString(good, "document.title") == "T2", "and shows its page")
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
    Win32.click(h.window.get(), cx, cy)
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
