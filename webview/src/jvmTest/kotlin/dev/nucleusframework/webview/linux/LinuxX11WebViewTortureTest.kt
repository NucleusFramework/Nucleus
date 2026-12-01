package dev.nucleusframework.webview.linux

import dev.nucleusframework.webview.torture.WebViewTortureSuite
import kotlin.test.Test

/**
 * WebKitGTK on GDK's X11 backend (`NUCLEUS_TAO_LINUX_RENDERER=x11`; XWayland on a Wayland
 * session): what X11 changes, the stacking of the embedded widget against the Compose surface
 * (ComposeNativeWebview#72) and input. Needs an X display, ImageMagick's `import` (the window's
 * pixels) and, like the Wayland suite, a writable `/dev/uinput` for real input.
 */
class LinuxX11WebViewTortureTest :
    WebViewTortureSuite(
        System.getProperty("os.name").orEmpty().startsWith("Linux") &&
            !System.getenv("DISPLAY").isNullOrEmpty() &&
            System
                .getenv("PATH")
                .orEmpty()
                .split(':')
                .any { java.io.File(it, "import").canExecute() },
    ) {
    override val childEnvironment: Map<String, String> = mapOf("NUCLEUS_TAO_LINUX_RENDERER" to "x11")

    override fun isFailureLine(line: String): Boolean =
        ("CRITICAL" in line && ("WebKit" in line || "Gtk" in line || "GLib-GObject" in line)) ||
            "SIGSEGV" in line ||
            "cleared a pending Kotlin exception" in line

    /** The scenario named by `-PwebviewScenario`, for reruns and debugging. */
    @Test fun `named scenario`() = namedScenario()

    @Test fun `the page shows where the WebView is laid out`() = scenario("visible")

    @Test fun `two WebViews share a window and get their own clicks`() = scenario("multi")

    @Test fun `random resizes converge`() = scenario("resize")

    @Test fun `typed keys and edit shortcuts reach the page`() = scenario("keyboard")

    @Test fun `a right click opens the context menu without crashing`() = scenario("context-menu")

    @Test fun `create and dispose churn leaks nothing and loses no callback`() =
        scenario("lifecycle", timeoutS = 120L + iterations * 3)

    @Test fun `a WebView moved to another parent is recreated alive`() = scenario("rehost")

    @Test fun `closing a window with live WebViews answers every call`() = scenario("window-close")

    @Test fun `concurrent captures each get an image`() = scenario("screenshot")
}
