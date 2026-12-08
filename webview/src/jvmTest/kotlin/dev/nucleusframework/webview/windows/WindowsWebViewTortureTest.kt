package dev.nucleusframework.webview.windows

import dev.nucleusframework.webview.torture.WebViewTortureSuite
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * WebView2 torture on Windows: the shared scenarios of [WebViewTortureSuite] plus the
 * Windows-only ones of [WindowsTortureOs]. Seeds are printed; rerun one with `-PwebviewSeed=<seed>`.
 */
class WindowsWebViewTortureTest : WebViewTortureSuite(System.getProperty("os.name").orEmpty().startsWith("Windows")) {
    /** The scenario named by `-PwebviewScenario`, for reruns and debugging. */
    @Test fun `named scenario`() = namedScenario()

    @Test fun `evaluateJavaScript returns every string intact and to its own caller`() = scenario("js-roundtrip")

    @Test fun `IPC messages arrive intact and in order`() = scenario("ipc")

    @Test fun `create and dispose churn leaks nothing and loses no callback`() =
        scenario("lifecycle", timeoutS = 120L + iterations * 3)

    @Test fun `two WebViews share a window and get their own clicks`() = scenario("multi")

    @Test fun `the API is usable from any thread`() = scenario("threads")

    @Test fun `a foreign window subclass does not break the window`() = scenario("subclass")

    @Test fun `a navigation storm settles on the last page`() = scenario("nav-storm")

    @Test fun `cookies round-trip under parallel calls`() = scenario("cookies")

    @Test fun `concurrent captures each get an image`() = scenario("screenshot")

    @Test fun `a recreated WebView is laid out in its slot`() = scenario("recreate")

    @Test fun `random resizes converge`() = scenario("resize")

    @Test fun `the JS bridge round-trips and survives a throwing handler`() = scenario("js-bridge")

    @Test fun `releasing a WebView from its own callbacks is safe`() = scenario("reentrancy")

    @Test fun `pages past the data URL limit load`() = scenario("big-html")

    @Test fun `profiles live in the app data folder and incognito ones are deleted`() = scenario("data-dir")

    @Test fun `a WebView that cannot be created stays empty and answers`() = scenario("create-failure", timeoutS = 240)

    @Test fun `closing a window with live WebViews answers every call`() = scenario("window-close")

    @Test fun `the request interceptor rejects and redirects`() = scenario("interceptor")

    @Test fun `clicks on WebViews that are not up do not wedge the window`() = scenario("click-pending")

    @Test fun `Compose content over a WebView takes its own clicks`() = scenario("overlay")

    @Test fun `a WebView moved to another parent is recreated alive`() = scenario("rehost")

    @Test fun `failed loads are reported in errorsForCurrentRequest`() = scenario("load-error")

    @Test fun `a WebView from LocalWebViewFactory is shown and kept alive`() = scenario("factory-keep-alive")

    @Test fun `the JVM exits with live WebViews and leaves no browser process`() =
        scenario("exit-live", timeoutS = 60) { exitCode, _ ->
            assertTrue(exitCode == 0, "the JVM exited with $exitCode")
            Thread.sleep(3000)
            val leftovers =
                ProcessHandle
                    .allProcesses()
                    .filter { p ->
                        p
                            .info()
                            .command()
                            .orElse("")
                            .endsWith("msedgewebview2.exe", ignoreCase = true) &&
                            p
                                .info()
                                .arguments()
                                .orElse(emptyArray())
                                .any { it.contains("nucleus-webview-torture") }
                    }.count()
            assertTrue(leftovers == 0L, "$leftovers WebView2 processes outlived the JVM")
        }
}
