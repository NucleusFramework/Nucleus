package dev.nucleusframework.window.tao

import dev.nucleusframework.window.tao.headful.HandleGetterDeadlockProbeMain
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Opt-in e2e (set `NUCLEUS_TAO_SMOKE=1`): on macOS, reading `nsWindowHandle`,
 * `nativeHandle`, `isMaximized` or `scaleFactor` from a thread other than the
 * Tao main thread must not deadlock while the window redraws.
 *
 * tao answers those getters on the main thread through a synchronous
 * `dispatch_sync`. The JNI getters held the `WINDOWS` lock across it, while the
 * main thread takes that lock to route every `drawRect:`: each waited on the
 * other forever. The probe ([HandleGetterDeadlockProbeMain]) runs in a child JVM
 * so a hang can be killed and reported.
 */
class TaoHandleGetterDeadlockE2ETest {
    @Test
    fun gettersPolledOffTheMainThreadDoNotDeadlockWithRedraws() {
        if (!System.getProperty("os.name", "").lowercase().contains("mac")) return
        if (System.getenv("NUCLEUS_TAO_SMOKE") == null) {
            println("SKIPPED: set NUCLEUS_TAO_SMOKE=1 to run the handle getter deadlock e2e")
            return
        }

        val java = File(File(System.getProperty("java.home"), "bin"), "java")
        assertTrue(java.isFile, "java launcher not found at $java")

        val pb = ProcessBuilder(java.absolutePath, "-XstartOnFirstThread", PROBE_MAIN_CLASS)
        // CLASSPATH env instead of -cp: the test classpath can exceed argv limits.
        pb.environment()["CLASSPATH"] = System.getProperty("java.class.path")
        pb.redirectErrorStream(true)

        val proc = pb.start()
        val output = StringBuilder()
        val pump =
            thread(name = "handle-getter-probe-output") {
                proc.inputStream.bufferedReader().forEachLine { synchronized(output) { output.appendLine(it) } }
            }
        val finished = proc.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        pump.join(PUMP_JOIN_MS)
        val out = synchronized(output) { output.toString() }.takeLast(MAX_REPORT_CHARS)
        println(out)

        assertTrue(finished, "probe timed out after ${PROBE_TIMEOUT_SECONDS}s\n$out")
        assertTrue(out.contains(HandleGetterDeadlockProbeMain.DONE_MARKER), "getters deadlocked\n$out")
        assertEquals(0, proc.exitValue(), "probe exited abnormally\n$out")
    }

    private companion object {
        const val PROBE_MAIN_CLASS = "dev.nucleusframework.window.tao.headful.HandleGetterDeadlockProbeMain"
        const val PROBE_TIMEOUT_SECONDS = 90L
        const val PUMP_JOIN_MS = 5_000L
        const val MAX_REPORT_CHARS = 8_000
    }
}
