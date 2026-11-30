package dev.nucleusframework.webview.linux

import dev.nucleusframework.webview.torture.Harness
import dev.nucleusframework.webview.torture.Slot
import dev.nucleusframework.webview.torture.check
import dev.nucleusframework.webview.torture.clickSlot
import dev.nucleusframework.webview.torture.clicksOf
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
        "visible" to { h, _, _ -> visible(h) },
        "exit-focused" to { h, _, _ -> exitFocused(h) },
    )

/**
 * The app exits while Compose holds the keyboard over a WebView: a click Compose kept on content
 * drawn over the WebView focuses the input box there. Closing the window removed that box, GTK
 * answered with a focus-out, and the host sent it to the scene it was closing (a Kotlin
 * exception the JNI callback swallowed: the suite fails on it).
 */
private fun exitFocused(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300, overlay = true))
    check(h.ready(slot), "WebView finished loading")
    Thread.sleep(500)
    val d = h.density
    h.os.click(h.window.get(), slot.windowX + (30 * d).toInt(), slot.windowY + (30 * d).toInt())
    check(waitFor(3000) { slot.overlayClicks.get() == 1 }, "Compose takes the click on its content over the WebView")
    check(clicksOf(h, slot) == 0, "and the page does not (${clicksOf(h, slot)})")
    dev.nucleusframework.webview.torture
        .onMain { h.scope.exitApplication() }
}

private fun near(
    argb: Int?,
    rgb: Int,
    tolerance: Int = 40,
): Boolean {
    argb ?: return false
    return listOf(16, 8, 0).all { shift ->
        kotlin.math.abs(((argb shr shift) and 0xFF) - ((rgb shr shift) and 0xFF)) <=
            tolerance
    }
}

private fun hex(argb: Int?): String = argb?.let { "#%06x".format(it and 0xFFFFFF) } ?: "null"

/**
 * X11: the page shows where the WebView is laid out, follows it, stacks like the composition
 * and leaves nothing behind (ComposeNativeWebview#72: the WebView rendered black, under the
 * Compose surface). Read back from the window's pixels.
 */
private fun visible(h: Harness) {
    if (!LinuxTortureOs.x11) {
        check(true, "X11 only (Wayland gives a client no way to read its pixels back)")
        return
    }
    val d = h.density

    fun center(slot: Slot) = (slot.windowX + (slot.w * d / 2).toInt()) to (slot.windowY + (slot.h * d / 2).toInt())

    fun pixelAt(p: Pair<Int, Int>) = LinuxTortureOs.pixel(p.first, p.second)
    val compose = composeTargetCenter(h)
    check(near(pixelAt(compose), 0x1565C0), "the oracle reads Compose's own pixels (${hex(pixelAt(compose))})")

    // Before WebKit's first frame the view shows its own background (white), not what lies
    // behind it: a page whose head blocks for 3 s has no frame for that long.
    val slow =
        h.add(
            Slot(
                3,
                "<html><head><script>var t=Date.now();while(Date.now()-t<3000){}</script></head>" +
                    "<body style='background:#c62828'></body></html>",
                10,
                10,
                300,
                200,
            ),
        )
    check(waitFor(5000) { slow.windowX >= 0 && slow.backend != null }, "a slow page's WebView is laid out")
    Thread.sleep(800)
    val blocked = pixelAt(center(slow))
    check(near(blocked, 0xFFFFFF), "before its first frame the WebView shows its background (${hex(blocked)})")
    h.remove(slow)
    check(waitFor(5000) { near(pixelAt(center(slow)), 0xEEEEEE) }, "and leaves nothing behind")

    val red = h.add(Slot(1, page(1, "#c62828"), 10, 10, 300, 200))
    check(h.ready(red), "WebView finished loading")
    val first = center(red)
    check(waitFor(5000) { near(pixelAt(first), 0xC62828) }, "the page shows in its slot (${hex(pixelAt(first))})")

    // Hover over the page, then back over Compose: Compose follows the pointer again without a
    // click (GDK dropped the host's motion after the pointer had been over the embed's window).
    LinuxTortureOs.hover(first.first, first.second)
    Thread.sleep(300)
    h.pointer = null
    LinuxTortureOs.hover(compose.first, compose.second)
    check(
        waitFor(3000) { h.pointer == compose },
        "Compose follows the pointer back from the page without a click (${h.pointer}, want $compose)",
    )

    dev.nucleusframework.webview.torture.onMain {
        red.x = 450
        red.y = 250
    }
    check(
        waitFor(5000) {
            center(red) != first && near(pixelAt(center(red)), 0xC62828)
        },
        "and follows its slot when it moves",
    )
    check(waitFor(3000) { near(pixelAt(first), 0xEEEEEE) }, "leaving Compose where it was (${hex(pixelAt(first))})")

    // A later WebView over it is on top where they overlap.
    val green = h.add(Slot(2, page(2, "#2e7d32"), 500, 300, 300, 200))
    check(h.ready(green), "a second WebView finished loading")
    val overlap = (green.windowX + (20 * d).toInt()) to (green.windowY + (20 * d).toInt())
    check(waitFor(5000) { near(pixelAt(overlap), 0x2E7D32) }, "the later WebView is on top (${hex(pixelAt(overlap))})")

    val last = center(red)
    h.remove(green)
    h.remove(red)
    check(
        waitFor(5000) { near(pixelAt(last), 0xEEEEEE) },
        "removed WebViews leave nothing behind (${hex(pixelAt(last))})",
    )
    val before = h.composeClicks.get()
    h.os.click(h.window.get(), compose.first, compose.second)
    check(waitFor(3000) { h.composeClicks.get() > before }, "Compose still takes clicks")
}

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
