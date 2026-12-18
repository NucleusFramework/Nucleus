package dev.nucleusframework.window.tao

import dev.nucleusframework.window.tao.headful.AwtFirstLaunchProbeMain
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Opt-in e2e for #1085 (set `NUCLEUS_TAO_SMOKE=1`): on macOS, launched without
 * `-XstartOnFirstThread`, an app that touches AWT before the Tao loop starts
 * must still launch and open a window, and a system quit (`terminate:`, the
 * Dock's Quit) must still reach that window as a close request.
 *
 * AWT then runs `NSApplicationAWT` on AppKit's main thread before Tao marshals
 * its loop there, so `applicationDidFinishLaunching:` has already been sent and
 * Tao's launch never fired; that application is no `TaoApp` either, so its
 * `terminate:` skipped the cancelable quit. The probe ([AwtFirstLaunchProbeMain])
 * runs in a child JVM because AWT's AppKit state is process-wide and set once.
 */
class TaoAwtFirstLaunchE2ETest {
    /** No `-XstartOnFirstThread`: AWT runs `[NSApp run]` itself — the launch of the issue. */
    @Test
    fun launchesAndOpensAWindowAfterAwtStartedAppKit() = runProbe(startOnFirstThread = false)

    /** With `-XstartOnFirstThread` AppKit is not running yet: the launch must still happen exactly once. */
    @Test
    fun launchesOnceOnTheFirstThreadAfterAwt() = runProbe(startOnFirstThread = true)

    private fun runProbe(startOnFirstThread: Boolean) {
        if (!System.getProperty("os.name", "").lowercase().contains("mac")) return
        if (System.getenv("NUCLEUS_TAO_SMOKE") == null) {
            println("SKIPPED: set NUCLEUS_TAO_SMOKE=1 to run the #1085 AWT-first launch e2e")
            return
        }

        val java = File(File(System.getProperty("java.home"), "bin"), "java")
        assertTrue(java.isFile, "java launcher not found at $java")

        val command = mutableListOf(java.absolutePath, "-Djava.awt.headless=false")
        if (startOnFirstThread) command += "-XstartOnFirstThread"
        command += PROBE_MAIN_CLASS
        val pb = ProcessBuilder(command)
        // CLASSPATH env instead of -cp: the test classpath can exceed argv limits.
        pb.environment()["CLASSPATH"] = System.getProperty("java.class.path")
        pb.redirectErrorStream(true)

        val proc = pb.start()
        val output = StringBuilder()
        val pump =
            thread(name = "awt-first-probe-output") {
                proc.inputStream.bufferedReader().forEachLine { synchronized(output) { output.appendLine(it) } }
            }
        val finished = proc.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        pump.join(PUMP_JOIN_MS)
        val out = synchronized(output) { output.toString() }.takeLast(MAX_REPORT_CHARS)

        assertTrue(finished, "probe timed out after ${PROBE_TIMEOUT_SECONDS}s\n$out")
        val launches = Regex(Regex.escape(AwtFirstLaunchProbeMain.LAUNCHED_MARKER)).findAll(out).count()
        assertEquals(1, launches, "expected exactly one launch callback\n$out")
        assertTrue(out.contains(AwtFirstLaunchProbeMain.WINDOW_MARKER), "no window opened\n$out")
        // A system quit (`terminate:`) must ask the window first, then end the loop normally.
        assertTrue(
            out.contains(AwtFirstLaunchProbeMain.CLOSE_REQUESTED_MARKER),
            "terminate: quit without asking the window to close\n$out",
        )
        assertTrue(out.contains(AwtFirstLaunchProbeMain.LOOP_EXITED_MARKER), "the Tao loop never returned\n$out")
        if (!startOnFirstThread) {
            // AWT's application outlives the Tao run: Tao must hand it back idle and with its
            // own delegate, not leave its polling timer spinning on AWT's run loop.
            val cpu =
                Regex(Regex.escape(AwtFirstLaunchProbeMain.HOST_CPU_MARKER) + """(\d+)""")
                    .find(out)
                    ?.groupValues
                    ?.get(1)
                    ?.toLong()
            assertTrue(
                cpu != null && cpu < MAX_IDLE_CPU_PERCENT,
                "the host kept burning CPU after the Tao run: $cpu%\n$out",
            )
            val delegate =
                Regex(Regex.escape(AwtFirstLaunchProbeMain.HOST_DELEGATE_MARKER) + """(\S+)""")
                    .find(out)
                    ?.groupValues
                    ?.get(1)
            assertTrue(
                delegate != null && delegate != "nil" && !delegate.startsWith("Tao"),
                "NSApp did not get its own delegate back after the run: $delegate\n$out",
            )
        }
        assertEquals(0, proc.exitValue(), "probe exited abnormally\n$out")
    }

    private companion object {
        const val PROBE_MAIN_CLASS = "dev.nucleusframework.window.tao.headful.AwtFirstLaunchProbeMain"
        const val PROBE_TIMEOUT_SECONDS = 60L
        const val PUMP_JOIN_MS = 5_000L
        const val MAX_REPORT_CHARS = 4_000
        const val MAX_IDLE_CPU_PERCENT = 30L
    }
}
