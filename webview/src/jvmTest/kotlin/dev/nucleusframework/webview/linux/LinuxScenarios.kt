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
        "webrtc" to { h, _, _ -> webrtc(h) },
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

/**
 * WebRTC and media streams are enabled on WebKitGTK and media permission requests can be
 * intercepted, denied, and granted (Nucleus#1001).
 */
@Suppress("LongMethod")
private fun webrtc(h: Harness) {
    val server =
        com.sun.net.httpserver.HttpServer
            .create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    val port = server.address.port
    val html = page(1, "#fafafa").toByteArray(Charsets.UTF_8)
    server.createContext("/") { exchange ->
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        exchange.sendResponseHeaders(200, html.size.toLong())
        exchange.responseBody.use { it.write(html) }
    }
    server.start()
    try {
        val origin = "http://127.0.0.1:$port"
        val slot = h.add(Slot(1, page(1, "#fafafa"), 10, 10, 400, 300))
        check(h.ready(slot), "WebView finished loading")
        dev.nucleusframework.webview.torture.onMain {
            slot.state.webView!!.loadUrl("$origin/")
        }
        check(
            waitFor(10_000) { h.jsString(slot, "window.location.origin") == origin },
            "loaded local secure origin $origin",
        )
        val hasMedia = h.jsString(slot, "typeof (navigator.mediaDevices && navigator.mediaDevices.getUserMedia)")
        check(hasMedia == "function", "navigator.mediaDevices.getUserMedia is available ($hasMedia)")

        // RTCPeerConnection requires WebKitGTK compiled with ENABLE_WEB_RTC=ON (some distro
        // packages such as Ubuntu compile it out; when present, verify peer connections work).
        val hasRtc = h.jsString(slot, "typeof RTCPeerConnection")
        if (hasRtc == "function") {
            h.js(
                slot,
                "window.__offer='';" +
                    "(async function(){" +
                    "try{var pc=new RTCPeerConnection();pc.createDataChannel('c');" +
                    "var o=await pc.createOffer();window.__offer=o&&o.type||'empty';pc.close();}" +
                    "catch(e){window.__offer='err:'+e.name+':'+e.message;}" +
                    "})()",
            )
            check(
                waitFor(5000) { h.jsString(slot, "window.__offer")?.isNotEmpty() == true },
                "RTCPeerConnection.createOffer settled (${h.jsString(slot, "window.__offer")})",
            )
            check(
                h.jsString(slot, "window.__offer") == "offer",
                "RTCPeerConnection.createOffer returned an offer (${h.jsString(slot, "window.__offer")})",
            )
        } else {
            dev.nucleusframework.webview.torture.log(
                "host WebKitGTK built without ENABLE_WEB_RTC (RTCPeerConnection=$hasRtc); skipping peer connection check",
            )
        }

        fun requestMedia(constraints: String): String? {
            h.js(
                slot,
                "window.__gum='';" +
                    "(async function(){" +
                    "try{var s=await navigator.mediaDevices.getUserMedia($constraints);" +
                    "s.getTracks().forEach(function(t){t.stop();});window.__gum='granted:'+s.getTracks().length;}" +
                    "catch(e){window.__gum='err:'+e.name;}" +
                    "})()",
            )
            waitFor(5000) { h.jsString(slot, "window.__gum")?.isNotEmpty() == true }
            return h.jsString(slot, "window.__gum")
        }

        // 1. Default (onPermissionRequest == null): denied.
        val defaultResult = requestMedia("{audio:true}")
        dev.nucleusframework.webview.torture
            .log("webrtc default getUserMedia(audio)=$defaultResult")
        check(defaultResult == "err:NotAllowedError", "unhandled getUserMedia is denied ($defaultResult)")

        // 2. Synchronous deny: handler receives origin & resources, second call is ignored.
        val seenOrigin =
            java.util.concurrent.atomic
                .AtomicReference<String>()
        val seenResources =
            java.util.concurrent.atomic.AtomicReference<
                Set<dev.nucleusframework.webview.permission.WebPermissionResource>,
            >()
        dev.nucleusframework.webview.torture.onMain {
            slot.state.onPermissionRequest = { req ->
                seenOrigin.set(req.origin)
                seenResources.set(req.resources)
                req.deny()
                req.grant() // idempotent: second call must be ignored
            }
        }
        val deniedResult = requestMedia("{audio:true}")
        check(deniedResult == "err:NotAllowedError", "synchronous deny rejects with NotAllowedError ($deniedResult)")
        check(seenOrigin.get() == origin, "permission request reports page origin (${seenOrigin.get()}, want $origin)")
        check(
            seenResources.get() == setOf(dev.nucleusframework.webview.permission.WebPermissionResource.Microphone),
            "permission request reports Microphone (${seenResources.get()})",
        )

        // 3. Asynchronous off-thread deny (simulates a confirmation dialog).
        val asyncDenySeen = java.util.concurrent.CountDownLatch(1)
        dev.nucleusframework.webview.torture.onMain {
            slot.state.onPermissionRequest = { req ->
                asyncDenySeen.countDown()
                Thread {
                    Thread.sleep(150)
                    req.deny()
                }.start()
            }
        }
        val asyncDenied = requestMedia("{audio:true}")
        check(asyncDenySeen.await(5, java.util.concurrent.TimeUnit.SECONDS), "async deny handler invoked")
        check(asyncDenied == "err:NotAllowedError", "async off-thread deny rejects with NotAllowedError ($asyncDenied)")

        // 4. Throwing handler: caught, logged, request denied safely.
        dev.nucleusframework.webview.torture.onMain {
            slot.state.onPermissionRequest = { error("handler boom") }
        }
        val thrownResult = requestMedia("{audio:true}")
        check(thrownResult == "err:NotAllowedError", "throwing permission handler denies safely ($thrownResult)")

        // 5. Asynchronous off-thread grant: request is allowed (not NotAllowedError).
        val asyncGrantSeen = java.util.concurrent.CountDownLatch(1)
        dev.nucleusframework.webview.torture.onMain {
            slot.state.onPermissionRequest = { req ->
                asyncGrantSeen.countDown()
                Thread {
                    Thread.sleep(150)
                    req.grant()
                }.start()
            }
        }
        val asyncGranted = requestMedia("{audio:true}")
        dev.nucleusframework.webview.torture
            .log("webrtc async-grant result=$asyncGranted")
        check(asyncGrantSeen.await(5, java.util.concurrent.TimeUnit.SECONDS), "async grant handler invoked")
        check(
            asyncGranted != null && asyncGranted != "err:NotAllowedError",
            "async granted getUserMedia is not rejected with NotAllowedError ($asyncGranted)",
        )

        // 6. Unanswered pending permission request when WebView is disposed: teardown denies cleanly.
        val pendingSlot = h.add(Slot(2, page(2, "#fafafa"), 420, 10, 300, 200))
        check(h.ready(pendingSlot), "second WebView finished loading")
        dev.nucleusframework.webview.torture.onMain {
            pendingSlot.state.webView!!.loadUrl("$origin/")
        }
        check(
            waitFor(10_000) { h.jsString(pendingSlot, "window.location.origin") == origin },
            "second WebView loaded local secure origin",
        )
        val pendingHeld =
            java.util.concurrent.atomic
                .AtomicReference<dev.nucleusframework.webview.permission.WebPermissionRequest>()
        val pendingLatch = java.util.concurrent.CountDownLatch(1)
        dev.nucleusframework.webview.torture.onMain {
            pendingSlot.state.onPermissionRequest = { req ->
                pendingHeld.set(req)
                pendingLatch.countDown()
            }
        }
        h.js(pendingSlot, "navigator.mediaDevices.getUserMedia({audio:true}).catch(function(){})")
        check(
            pendingLatch.await(5, java.util.concurrent.TimeUnit.SECONDS),
            "pending permission request arrived before dispose",
        )
        h.remove(pendingSlot)
        Thread.sleep(300)
        // Answering a stale request after teardown must be a safe no-op.
        pendingHeld.get()?.grant()
        Thread.sleep(200)
        check(true, "disposing a WebView with an unanswered permission request is safe")

        // 7. Re-entrancy: disposing a WebView synchronously inside onPermissionRequest is safe.
        val reentrantSlot = h.add(Slot(3, page(3, "#fafafa"), 420, 230, 300, 200))
        check(h.ready(reentrantSlot), "third WebView finished loading")
        dev.nucleusframework.webview.torture.onMain {
            reentrantSlot.state.webView!!.loadUrl("$origin/")
        }
        check(
            waitFor(10_000) { h.jsString(reentrantSlot, "window.location.origin") == origin },
            "third WebView loaded local secure origin",
        )
        val reentrantLatch = java.util.concurrent.CountDownLatch(1)
        dev.nucleusframework.webview.torture.onMain {
            reentrantSlot.state.onPermissionRequest = {
                h.slots.remove(reentrantSlot)
                reentrantLatch.countDown()
            }
        }
        h.js(reentrantSlot, "navigator.mediaDevices.getUserMedia({audio:true}).catch(function(){})")
        check(
            reentrantLatch.await(5, java.util.concurrent.TimeUnit.SECONDS),
            "re-entrant permission handler ran and removed its own WebView",
        )
        Thread.sleep(300)
        check(h.jsString(slot, "document.title") == "T1", "first WebView still answers after re-entrant teardown")
    } finally {
        server.stop(0)
    }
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
