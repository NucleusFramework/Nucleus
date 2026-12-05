package dev.nucleusframework.webview.macos

import dev.nucleusframework.webview.torture.WebViewTortureSuite
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * WKWebView torture on macOS: the shared scenarios of [WebViewTortureSuite] plus the
 * macOS-only ones of [MacTortureOs]. The child runs with zombies and scribbled frees, so a
 * message to a released view or a read of freed memory crashes it instead of passing by luck,
 * and with libobjc reporting every object autoreleased without a pool.
 */
class MacWebViewTortureTest : WebViewTortureSuite(System.getProperty("os.name").orEmpty().startsWith("Mac")) {
    override val childEnvironment: Map<String, String> =
        mapOf("NSZombieEnabled" to "YES", "MallocScribble" to "1", "OBJC_DEBUG_MISSING_POOLS" to "YES")

    // An object autoreleased on a thread without a pool leaks (a JNI call from a plain thread).
    // Only classes the WebView code makes and WebKit does not also autorelease on its own threads:
    // it leaves NSURL and WKRBSAssertionDelegate behind there, and one NSHTTPCookie per store on
    // its first setCookie (a bare Objective-C setCookie shows the same).
    override fun isFailureLine(line: String): Boolean =
        "autoreleased with no pool in place" in line && ourClass.containsMatchIn(line)

    private val ourClass = Regex("""of class (NSMutableURLRequest|NucleusWebView|NucleusScriptHandler) """)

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

    @Test fun `data directories name separate stores`() = scenario("data-dir")

    @Test fun `HTML holding a lone surrogate loads`() = scenario("lossy-html")

    @Test fun `failed loads are reported in errorsForCurrentRequest`() = scenario("load-error")

    @Test fun `files dragged onto the page reach its drop zone`() = scenario("drop")

    @Test fun `the JS bridge survives location hash changes`() = scenario("hash-bridge")

    @Test fun `the JVM exits with live WebViews`() =
        scenario("exit-live", timeoutS = 60) { exitCode, _ ->
            assertTrue(exitCode == 0, "the JVM exited with $exitCode")
        }
}
