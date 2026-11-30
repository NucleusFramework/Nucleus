package dev.nucleusframework.webview.linux

import dev.nucleusframework.webview.torture.Harness
import dev.nucleusframework.webview.torture.Slot
import dev.nucleusframework.webview.torture.check
import dev.nucleusframework.webview.torture.clickSlot
import dev.nucleusframework.webview.torture.composeTargetCenter
import dev.nucleusframework.webview.torture.dataDirectories
import dev.nucleusframework.webview.torture.loadError
import dev.nucleusframework.webview.torture.lossyHtml
import dev.nucleusframework.webview.torture.page
import dev.nucleusframework.webview.torture.pageBackground
import dev.nucleusframework.webview.torture.waitFor
import kotlin.random.Random

internal val linuxScenarios: Map<String, (Harness, Random, Int) -> Unit> =
    mapOf(
        "keyboard" to { h, _, _ -> keyboard(h) },
        "page-background" to { h, _, _ -> pageBackground(h) },
        "data-dir" to { h, _, _ -> dataDirectories(h) },
        "lossy-html" to { h, _, _ -> lossyHtml(h) },
        "load-error" to { h, _, _ -> loadError(h) },
        "context-menu" to { h, _, _ -> contextMenu(h) },
    )

/**
 * A right click opens WebKit's context menu without taking the app down (ComposeNativeWebview#45:
 * a crash on Ubuntu 22.04); Escape closes it and the page and Compose still take clicks.
 */
private fun contextMenu(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#fafafa", "<p>select me</p>"), 10, 10, 400, 300))
    check(h.ready(slot), "WebView finished loading")
    Thread.sleep(300)
    h.js(slot, "window.__menus=0;document.addEventListener('contextmenu',function(){window.__menus++})")
    repeat(3) { round ->
        val d = h.density
        LinuxTortureOs.rightClick(slot.windowX + (slot.w * d / 2).toInt(), slot.windowY + (slot.h * d / 2).toInt())
        check(
            waitFor(3000) { h.js(slot, "window.__menus") == "${round + 1}" },
            "round $round: the right click reaches the page (${h.js(slot, "window.__menus")})",
        )
        Thread.sleep(700) // the menu is up
        LinuxTortureOs.chord(Uinput.KEY_ESC)
        Thread.sleep(400)
    }
    check(h.jsString(slot, "document.title") == "T1", "the page still answers after the menus")
    // Right clicks count as mousedown too: compare with the count before the left click.
    val downs = h.js(slot, "window.__clicks||0")?.toIntOrNull() ?: 0
    clickSlot(h, slot)
    check(
        waitFor(3000) { (h.js(slot, "window.__clicks||0")?.toIntOrNull() ?: 0) == downs + 1 },
        "and takes a left click",
    )
    val (cx, cy) = composeTargetCenter(h)
    val before = h.composeClicks.get()
    h.os.click(h.window.get(), cx, cy)
    check(waitFor(3000) { h.composeClicks.get() > before }, "Compose still takes clicks")
}

/**
 * A click gives the page the keyboard: typed keys and the edit shortcuts reach its input; once
 * a click gave Compose the keyboard back, Ctrl+A leaves the page alone. Uses the clipboard.
 */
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
    LinuxTortureOs.type("nucleus")

    fun value() = h.jsString(slot, "document.getElementById('f').value")
    check(waitFor(3000) { value() == "nucleus" }, "typed keys reach the input (${value()})")
    val selection = "(function(f){return f.selectionStart+'-'+f.selectionEnd})(document.getElementById('f'))"
    val ctrl = Uinput.KEY_LEFTCTRL
    LinuxTortureOs.chord(ctrl, Uinput.KEY_A)
    check(
        waitFor(3000) { h.js(slot, selection) == "\"0-7\"" },
        "Ctrl+A selects the whole input (${h.js(slot, selection)})",
    )
    LinuxTortureOs.chord(ctrl, Uinput.KEY_C)
    Thread.sleep(200)
    LinuxTortureOs.chord(ctrl, Uinput.KEY_X)
    check(waitFor(3000) { value() == "" }, "Ctrl+X cuts it (${value()})")
    LinuxTortureOs.chord(ctrl, Uinput.KEY_V)
    check(waitFor(3000) { value() == "nucleus" }, "Ctrl+V pastes what Ctrl+C copied (${value()})")
    // WebKitGTK binds no undo key (GtkTextView has none in GTK 3): the backend does.
    LinuxTortureOs.chord(ctrl, Uinput.KEY_Z)
    check(waitFor(3000) { value() == "" }, "Ctrl+Z undoes the paste (${value()})")
    LinuxTortureOs.chord(ctrl, Uinput.KEY_LEFTSHIFT, Uinput.KEY_Z)
    check(waitFor(3000) { value() == "nucleus" }, "Ctrl+Shift+Z redoes it (${value()})")
    // A page that handles Ctrl+Z itself keeps it.
    h.js(
        slot,
        "document.addEventListener('keydown',function(e){" +
            "if(e.ctrlKey&&e.key==='z'){e.preventDefault();window.__own=1}})",
    )
    LinuxTortureOs.chord(ctrl, Uinput.KEY_Z)
    check(waitFor(3000) { h.js(slot, "window.__own||0") == "1" }, "the page sees its own Ctrl+Z")
    Thread.sleep(300)
    check(value() == "nucleus", "and no undo runs behind its back (${value()})")

    // A click on Compose takes the keyboard back: Ctrl+A no longer reaches the page.
    val (cx, cy) = composeTargetCenter(h)
    val clicks = h.composeClicks.get()
    h.os.click(h.window.get(), cx, cy)
    check(waitFor(3000) { h.composeClicks.get() > clicks }, "Compose takes the click")
    Thread.sleep(300)
    val before = h.js(slot, selection)
    LinuxTortureOs.chord(ctrl, Uinput.KEY_A)
    LinuxTortureOs.type("q")
    Thread.sleep(500)
    check(
        h.js(slot, selection) == before && value() == "nucleus",
        "keys leave the page alone once Compose has the keyboard ($before -> ${h.js(slot, selection)}, ${value()})",
    )
}
