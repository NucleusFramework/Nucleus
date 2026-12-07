package dev.nucleusframework.webview.linux

import dev.nucleusframework.webview.torture.WebViewTortureSuite
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * WebKitGTK torture on Linux: the shared scenarios of [WebViewTortureSuite] plus the ones of
 * [LinuxTortureOs]. Needs a Wayland session (the embedding shows through a hole of the Wayland
 * Compose surface) and a writable `/dev/uinput` for real input.
 */
class LinuxWebViewTortureTest :
    WebViewTortureSuite(
        System
            .getProperty(
                "os.name",
            ).orEmpty()
            .startsWith("Linux") &&
            !System.getenv("WAYLAND_DISPLAY").isNullOrEmpty(),
    ) {
    // GLib criticals of the WebView code are bugs, whatever the checks said.
    override fun isFailureLine(line: String): Boolean =
        ("CRITICAL" in line && ("WebKit" in line || "Gtk" in line || "GLib-GObject" in line)) ||
            "SIGSEGV" in line ||
            // A Kotlin exception a JNI callback swallowed (one reached a closed ComposeScene on window close).
            "cleared a pending Kotlin exception" in line

    /** The scenario named by `-PwebviewScenario`, for reruns and debugging. */
    @Test fun `named scenario`() = namedScenario()

    @Test fun `evaluateJavaScript returns every string intact and to its own caller`() = scenario("js-roundtrip")

    @Test fun `IPC messages arrive intact and in order`() = scenario("ipc")

    @Test fun `create and dispose churn leaks nothing and loses no callback`() =
        scenario("lifecycle", timeoutS = 120L + iterations * 3)

    @Test fun `two WebViews share a window and get their own clicks`() = scenario("multi")

    @Test fun `the API is usable from any thread`() = scenario("threads")

    @Test fun `a navigation storm settles on the last page`() = scenario("nav-storm")

    @Test fun `cookies round-trip under parallel calls`() = scenario("cookies")

    @Test fun `concurrent captures each get an image`() = scenario("screenshot")

    @Test fun `a recreated WebView is laid out in its slot`() = scenario("recreate")

    @Test fun `random resizes converge`() = scenario("resize")

    @Test fun `the JS bridge round-trips and survives a throwing handler`() = scenario("js-bridge")

    @Test fun `releasing a WebView from its own callbacks is safe`() = scenario("reentrancy")

    @Test fun `large pages load`() = scenario("big-html")

    @Test fun `closing a window with live WebViews answers every call`() = scenario("window-close")

    @Test fun `the request interceptor rejects and redirects`() = scenario("interceptor")

    @Test fun `a WebView moved to another parent is recreated alive`() = scenario("rehost")

    @Test fun `a WebView from LocalWebViewFactory is shown and kept alive`() = scenario("factory-keep-alive")

    @Test fun `typed keys and edit shortcuts reach the page`() = scenario("keyboard")

    @Test fun `the page background is not overridden`() = scenario("page-background")

    @Test fun `data directories name separate profiles`() = scenario("data-dir")

    @Test fun `HTML holding a lone surrogate loads`() = scenario("lossy-html")

    @Test fun `failed loads are reported in errorsForCurrentRequest`() = scenario("load-error")

    @Test fun `the JS bridge survives location hash changes`() = scenario("hash-bridge")

    @Test fun `a right click opens the context menu without crashing`() = scenario("context-menu")

    @Test fun `media streams and permission requests work on WebKitGTK`() = scenario("webrtc")

    @Test fun `the app exits cleanly while Compose holds the keyboard over a WebView`() =
        scenario("exit-focused", timeoutS = 60) { exitCode, _ ->
            assertTrue(exitCode == 0, "the JVM exited with $exitCode")
        }

    @Test fun `the JVM exits with live WebViews`() =
        scenario("exit-live", timeoutS = 60) { exitCode, _ ->
            assertTrue(exitCode == 0, "the JVM exited with $exitCode")
        }
}
