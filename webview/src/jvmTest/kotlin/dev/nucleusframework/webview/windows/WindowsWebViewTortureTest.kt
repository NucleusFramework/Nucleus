package dev.nucleusframework.webview.windows

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * WebView2 torture on Windows: each scenario runs [main] of `WebViewTortureMain` in its own JVM
 * (a real `nucleusApplication`, Tao loop and WebView2 runtime) and fails with the checks it
 * reported. Seeds are printed; rerun one with `-PwebviewSeed=<seed>`.
 */
class WindowsWebViewTortureTest {
    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows")

    private fun seed(): Long = System.getProperty("nucleus.webview.torture.seed")?.toLongOrNull() ?: System.nanoTime()

    private val iterations = System.getProperty("nucleus.webview.torture.iterations")?.toIntOrNull() ?: 30

    private fun scenario(
        name: String,
        timeoutS: Long = 120,
        verify: (exitCode: Int?, lines: List<String>) -> Unit = { _, _ -> },
    ) {
        if (!isWindows) return
        val seed = seed()
        println("[torture] WebView $name seed=$seed")
        val java = File(System.getProperty("java.home"), "bin/java.exe").path
        val process =
            ProcessBuilder(
                java,
                "-cp",
                System.getProperty("java.class.path"),
                "dev.nucleusframework.webview.windows.WebViewTortureMainKt",
                name,
                seed.toString(),
                iterations.toString(),
            ).redirectErrorStream(true).start()
        val lines = mutableListOf<String>()
        val reader = Thread { process.inputStream.bufferedReader().forEachLine { synchronized(lines) { lines += it } } }
        reader.start()
        val exited = process.waitFor(timeoutS, TimeUnit.SECONDS)
        if (!exited) process.destroyForcibly()
        reader.join(2000)
        val all = synchronized(lines) { lines.toList() }
        // The whole child output, for the failures the CHECK lines do not explain.
        File(
            "build/torture",
        ).apply { mkdirs() }.resolve("$name.log").writeText(all.joinToString(System.lineSeparator()))
        val checks = all.filter { it.startsWith("CHECK ") || it.startsWith("DONE") || it.startsWith("LOG ") }
        checks.forEach { println("[torture] $it") }
        val failed = checks.filter { it.startsWith("CHECK fail") }
        if (!exited || failed.isNotEmpty() || checks.none { it.startsWith("DONE") }) {
            val tail = all.filterNot { it.startsWith("CHECK ok") }.takeLast(40)
            fail("WebView $name (seed=$seed, exited=$exited):\n" + (failed.ifEmpty { tail }).joinToString("\n"))
        }
        assertTrue(checks.any { it.startsWith("CHECK ok") }, "no check ran")
        verify(if (exited) process.exitValue() else null, all)
    }

    /** The scenario named by `-PwebviewScenario`, for reruns and debugging. */
    @Test fun `named scenario`() {
        val name = System.getProperty("nucleus.webview.torture.scenario").orEmpty()
        if (name.isNotEmpty()) scenario(name)
    }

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

    @Test fun `a WebView moved to another parent is recreated alive`() = scenario("rehost")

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
