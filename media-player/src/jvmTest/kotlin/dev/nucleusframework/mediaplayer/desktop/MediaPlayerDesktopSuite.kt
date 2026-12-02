package dev.nucleusframework.mediaplayer.desktop

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.mediaplayer.conformance.PlayerConformance
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The desktop runner: every [PlayerConformance] scenario and every desktop torture scenario, each
 * in its own JVM running a real `nucleusApplication` (`MediaHarnessMain`), against the engine of
 * the running OS. Headful: it opens an always-on-top window and reads the screen back.
 *
 * Opt in with `-PmediaE2e=true` (the default `check` skips it); rerun one scenario with
 * `--tests '*MediaPlayerDesktopSuite*' -PmediaScenario=conformance:seek-paused` (or `conformance:audio-*`), replay a torture
 * seed with `-PmediaSeed=<seed>`. Each child's output goes to `build/media-e2e/<scenario>.log`.
 */
@RunWith(Parameterized::class)
class MediaPlayerDesktopSuite(
    private val scenario: String,
) {
    @Test
    fun run() {
        assumeTrue("media E2E disabled (-PmediaE2e=true)", System.getProperty("nucleus.mediaplayer.e2e") == "true")
        val only = System.getProperty("nucleus.mediaplayer.scenario").orEmpty()
        // A comma-separated list of names, each possibly ending with `*` (`conformance:audio-*`).
        assumeTrue(
            only.isEmpty() ||
                only.split(',').any { scenario == it || (it.endsWith('*') && scenario.startsWith(it.dropLast(1))) },
        )
        val seed = System.getProperty("nucleus.mediaplayer.seed")?.toLongOrNull() ?: System.nanoTime()
        val iterations = System.getProperty("nucleus.mediaplayer.iterations")?.toIntOrNull() ?: 30
        println("[media] $scenario seed=$seed")
        val exe = if (Platform.Current == Platform.Windows) "java.exe" else "java"
        val process =
            ProcessBuilder(
                File(File(System.getProperty("java.home"), "bin"), exe).path,
                "-Dnucleus.mediaplayer.fixtures=${System.getProperty("nucleus.mediaplayer.fixtures")}",
                // MediaDownloads stores into the build directory, not the user's data.
                "-Dnucleus.media.downloadsDir=${java.io.File("build/media-downloads").absolutePath}",
                // Linux: the window is on X11 (below), so is the read-back, even in a Wayland session.
                "-Dnucleus.screencapture.linuxBackend=x11",
                "-cp",
                System.getProperty("java.class.path"),
                "dev.nucleusframework.mediaplayer.desktop.MediaHarnessMainKt",
                scenario,
                seed.toString(),
                iterations.toString(),
            ).redirectErrorStream(true)
                .apply {
                    // Linux: the screen is read back from the X server (a Wayland compositor gives no
                    // window's pixels to a client), XWayland under a Wayland session.
                    if (Platform.Current == Platform.Linux && System.getenv("NUCLEUS_TAO_LINUX_RENDERER") == null) {
                        environment()["NUCLEUS_TAO_LINUX_RENDERER"] = "x11"
                    }
                }.start()
        val lines = mutableListOf<String>()
        val reader = Thread { process.inputStream.bufferedReader().forEachLine { synchronized(lines) { lines += it } } }
        reader.start()
        val timeoutS = if (scenario.startsWith("torture:")) 300L + iterations * 4 else 120L
        val exited = process.waitFor(timeoutS, TimeUnit.SECONDS)
        if (!exited) process.destroyForcibly()
        reader.join(2_000)
        val all = synchronized(lines) { lines.toList() }
        File("build/media-e2e")
            .apply {
                mkdirs()
            }.resolve("${scenario.replace(':', '-')}.log")
            .writeText(all.joinToString("\n"))
        all
            .filter {
                it.startsWith("CHECK ") || it.startsWith("NOTE ") || it.startsWith("METRIC ") || it.startsWith("DONE")
            }.forEach { println("[media] $it") }

        if (scenario == "torture:exit-live") {
            assertTrue(
                exited && process.exitValue() == 0,
                "the JVM exits promptly and cleanly with live players (exited=$exited)",
            )
            return
        }
        val failed = all.filter { it.startsWith("CHECK fail") }
        if (!exited || failed.isNotEmpty() || all.none { it.startsWith("DONE") }) {
            fail("$scenario (seed=$seed, exited=$exited):\n" + failed.ifEmpty { all.takeLast(40) }.joinToString("\n"))
        }
        assertTrue(all.any { it.startsWith("CHECK ok") }, "no check ran")
    }

    companion object {
        private val TORTURE =
            listOf(
                "churn",
                "threads",
                "seek-storm",
                "open-storm",
                "multi",
                "dispose-from-callback",
                "fullscreen",
                "http",
                "http-stall",
                "file-uri-forms",
                "exit-live",
                "wmv",
                "blur",
                "content-scale-clip",
            )

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun scenarios(): List<String> =
            PlayerConformance.scenarios.map { "conformance:${it.name}" } + TORTURE.map { "torture:$it" }
    }
}
