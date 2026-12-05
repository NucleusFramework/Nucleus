package dev.nucleusframework.webview.macos

import dev.nucleusframework.webview.torture.Harness
import dev.nucleusframework.webview.torture.Slot
import dev.nucleusframework.webview.torture.TortureOs
import dev.nucleusframework.webview.torture.check
import dev.nucleusframework.webview.torture.clickSlot
import dev.nucleusframework.webview.torture.dataDirectories
import dev.nucleusframework.webview.torture.loadError
import dev.nucleusframework.webview.torture.lossyHtml
import dev.nucleusframework.webview.torture.onMain
import dev.nucleusframework.webview.torture.page
import dev.nucleusframework.webview.torture.pageBackground
import dev.nucleusframework.webview.torture.waitFor
import kotlin.random.Random

/** AppKit side of the torture: NSEvents posted to the app, WebKit content processes, threads / fds / Mach ports. */
internal object MacTortureOs : TortureOs {
    @Volatile private var scale = 1.0

    override fun prepare(h: Harness) {
        scale = h.density.toDouble()
        onMain { AppKit.activate(h.window.get()) }
        Thread.sleep(300)
    }

    override fun click(
        window: Long,
        x: Int,
        y: Int,
    ) = onMain { AppKit.click(window, x, y, scale) }

    override fun engineProcesses(): Int = AppKit.webContentProcesses()

    override fun resources(): Map<String, Int> =
        mapOf(
            "threads" to AppKit.threadCount(),
            "file descriptors" to AppKit.fileDescriptors(),
            "Mach ports" to AppKit.machPorts(),
        )

    override val resourceSlack: Map<String, Int> = mapOf("threads" to 25, "file descriptors" to 25, "Mach ports" to 150)

    // WebKit keeps 3 Mach ports of every WKWebView it ever made (a bare Objective-C loop creating,
    // loading and releasing WKWebViews shows it); this process shows about 5.
    override val resourceSlackPerView: Map<String, Int> = mapOf("Mach ports" to 6)

    // JavaScriptCore strings are UTF-16 end to end: everything comes back as sent.
    override fun engineString(s: String): String = s

    override val scenarios: Map<String, (Harness, Random, Int) -> Unit> =
        mapOf(
            "keyboard" to { h, _, _ -> keyboard(h) },
            "page-background" to { h, _, _ -> pageBackground(h) },
            "data-dir" to { h, _, _ -> dataDir(h) },
            "lossy-html" to { h, _, _ -> lossyHtml(h) },
            "load-error" to { h, _, _ -> loadError(h) },
            "drop" to { h, _, _ -> drop(h) },
        )
}

/** Keys reach the page once a click gave it the keyboard, and leave it once Compose takes it back. */
private fun keyboard(h: Harness) {
    val slot =
        h.add(
            Slot(
                1,
                page(1, "#fafafa", "<input id=f style='position:fixed;left:0;top:0;width:100%;height:100%'>"),
                10,
                10,
                400,
                200,
            ),
        )
    check(h.ready(slot), "WebView finished loading")
    Thread.sleep(300)
    clickSlot(h, slot)
    check(
        waitFor(3000) { h.jsString(slot, "document.activeElement && document.activeElement.id") == "f" },
        "a click puts the caret in the page's input",
    )
    onMain { AppKit.type(h.window.get(), "nucleus") }

    fun value() = h.jsString(slot, "document.getElementById('f').value")
    check(waitFor(3000) { value() == "nucleus" }, "typed keys reach the input (${value()})")

    // Edit shortcuts (ComposeNativeWebview#68): they went unhandled and beeped. The user's
    // pasteboard is put back afterwards.
    val window = h.window.get()
    val saved = onMain { AppKit.savePasteboard() }
    try {
        fun shortcut(
            c: Char,
            shift: Boolean = false,
        ) = onMain { AppKit.key(window, c, command = true, shift = shift) }
        shortcut('a')
        check(
            waitFor(3000) {
                h.js(slot, "(function(f){return f.selectionStart+'-'+f.selectionEnd})(document.getElementById('f'))") ==
                    "\"0-7\""
            },
            "⌘A selects the whole input",
        )
        shortcut('c')
        check(waitFor(3000) { onMain { AppKit.pasteboardString() } == "nucleus" }, "⌘C copies the selection")
        shortcut('x')
        check(waitFor(3000) { value() == "" }, "⌘X cuts it (${value()})")
        onMain { AppKit.setPasteboardString("pasted") }
        shortcut('v')
        check(waitFor(3000) { value() == "pasted" }, "⌘V pastes (${value()})")
        shortcut('z')
        check(waitFor(3000) { value() == "" }, "⌘Z undoes the paste (${value()})")
        shortcut('z', shift = true)
        check(waitFor(3000) { value() == "pasted" }, "⇧⌘Z redoes it (${value()})")
    } finally {
        onMain { AppKit.restorePasteboard(saved) }
    }

    // Compose keeps its own shortcuts: once its view has the keyboard, ⌘A does not reach the page.
    val selection = "(function(f){return f.selectionStart+'-'+f.selectionEnd})(document.getElementById('f'))"
    onMain { AppKit.focusHost(window) }
    Thread.sleep(300)
    val before = h.js(slot, selection)
    onMain { AppKit.key(window, 'a', command = true) }
    Thread.sleep(500)
    val after = h.js(slot, selection)
    check(
        after == before && after != "\"0-6\"",
        "⌘A leaves the page alone once Compose has the keyboard ($before -> $after)",
    )
}

/** Data stores by identifier (what a data directory names on macOS) need macOS 14. */
private fun dataDir(h: Harness) {
    val osMajor =
        System
            .getProperty("os.version")
            .substringBefore('.')
            .toInt()
    if (osMajor < 14) {
        check(true, "data stores by identifier need macOS 14 (skipped on $osMajor)")
        return
    }
    dataDirectories(h)
}
