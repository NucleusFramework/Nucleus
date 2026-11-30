package dev.nucleusframework.webview.macos

import dev.nucleusframework.webview.cookie.Cookie
import dev.nucleusframework.webview.torture.Harness
import dev.nucleusframework.webview.torture.Slot
import dev.nucleusframework.webview.torture.TortureOs
import dev.nucleusframework.webview.torture.check
import dev.nucleusframework.webview.torture.clickSlot
import dev.nucleusframework.webview.torture.onMain
import dev.nucleusframework.webview.torture.page
import dev.nucleusframework.webview.torture.waitFor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
    check(
        waitFor(3000) { h.jsString(slot, "document.getElementById('f').value") == "nucleus" },
        "typed keys reach the input (${h.jsString(slot, "document.getElementById('f').value")})",
    )
}

/** The page's own background shows: a stylesheet once forced every page white. */
private fun pageBackground(h: Harness) {
    val slot = h.add(Slot(1, page(1, "#c62828"), 10, 10, 200, 150))
    check(h.ready(slot), "WebView finished loading")
    Thread.sleep(500)
    val shot =
        runBlocking {
            withTimeoutOrNull(10_000) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    slot.state.webView!!.captureScreenshotOrNull()
                }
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
 * A data directory names a website data store of its own: two WebViews on the same directory
 * share cookies, a WebView on another one (or incognito) does not see them.
 */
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
    val run = System.nanoTime().toString()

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
    val a1 = slot(1, "/tmp/nucleus-webview-torture/a-$run")
    val a2 = slot(2, "/tmp/nucleus-webview-torture/a-$run")
    val b = slot(3, "/tmp/nucleus-webview-torture/b-$run")
    val private = slot(4, "/tmp/nucleus-webview-torture/a-$run", incognito = true)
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

/** HTML holding a lone surrogate still loads (it used to load nothing at all). */
private fun lossyHtml(h: Harness) {
    val slot = h.add(Slot(1, "<html><head><title>lone \uD800 ok</title></head><body>x</body></html>", 10, 10, 200, 150))
    check(h.ready(slot), "WebView finished loading")
    val title = h.jsString(slot, "document.title")
    check(title == "lone \uFFFD ok", "the page loads with U+FFFD in place of the surrogate ($title)")
}
