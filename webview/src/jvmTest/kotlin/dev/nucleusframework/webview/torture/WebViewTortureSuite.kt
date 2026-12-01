package dev.nucleusframework.webview.torture

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Runs each scenario as `WebViewTortureMain` in its own JVM (a real `nucleusApplication`, Tao
 * loop and engine) and fails with the checks it reported. Seeds are printed; rerun one with
 * `-PwebviewSeed=<seed>`. The child's whole output goes to `build/torture/<scenario>.log`.
 */
abstract class WebViewTortureSuite(
    private val enabled: Boolean,
) {
    private fun seed(): Long = System.getProperty("nucleus.webview.torture.seed")?.toLongOrNull() ?: System.nanoTime()

    protected val iterations: Int = System.getProperty("nucleus.webview.torture.iterations")?.toIntOrNull() ?: 30

    /** Environment of the child JVM on top of this one's. */
    protected open val childEnvironment: Map<String, String> = emptyMap()

    /** Lines of the child's output that fail the scenario whatever its checks said. */
    protected open fun isFailureLine(line: String): Boolean = false

    protected fun scenario(
        name: String,
        timeoutS: Long = 120,
        verify: (exitCode: Int?, lines: List<String>) -> Unit = { _, _ -> },
    ) {
        if (!enabled) return
        val seed = seed()
        println("[torture] WebView $name seed=$seed")
        val exe = if (System.getProperty("os.name").orEmpty().startsWith("Windows")) "java.exe" else "java"
        val java = File(File(System.getProperty("java.home"), "bin"), exe).path
        val process =
            ProcessBuilder(
                java,
                "-cp",
                System.getProperty("java.class.path"),
                "dev.nucleusframework.webview.torture.WebViewTortureMainKt",
                name,
                seed.toString(),
                iterations.toString(),
            ).redirectErrorStream(true)
                .apply { environment().putAll(childEnvironment) }
                .start()
        val lines = mutableListOf<String>()
        val reader = Thread { process.inputStream.bufferedReader().forEachLine { synchronized(lines) { lines += it } } }
        reader.start()
        val exited = process.waitFor(timeoutS, TimeUnit.SECONDS)
        if (!exited) process.destroyForcibly()
        reader.join(2000)
        val all = synchronized(lines) { lines.toList() }
        // The whole child output, for the failures the CHECK lines do not explain.
        File("build/torture")
            .apply { mkdirs() }
            .resolve("$name.log")
            .writeText(all.joinToString(System.lineSeparator()))
        val checks = all.filter { it.startsWith("CHECK ") || it.startsWith("DONE") || it.startsWith("LOG ") }
        checks.forEach { println("[torture] $it") }
        val failed = checks.filter { it.startsWith("CHECK fail") } + all.filter(::isFailureLine).distinct().take(20)
        if (!exited || failed.isNotEmpty() || checks.none { it.startsWith("DONE") }) {
            val tail = all.filterNot { it.startsWith("CHECK ok") }.takeLast(40)
            fail("WebView $name (seed=$seed, exited=$exited):\n" + (failed.ifEmpty { tail }).joinToString("\n"))
        }
        assertTrue(checks.any { it.startsWith("CHECK ok") }, "no check ran")
        verify(if (exited) process.exitValue() else null, all)
    }

    /** The scenario named by `-PwebviewScenario`, for reruns and debugging. */
    protected fun namedScenario() {
        val name = System.getProperty("nucleus.webview.torture.scenario").orEmpty()
        if (name.isNotEmpty()) scenario(name)
    }
}
