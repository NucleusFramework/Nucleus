package dev.nucleusframework.systeminfo

import dev.nucleusframework.core.runtime.Platform
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Drives the Windows power monitor in a child JVM ([PowerProbe]), so a native crash (a callback
 * outliving its generation) fails the test instead of the runner.
 *
 * Opt-in, as they change the machine's state:
 * - `-Dnucleus.systeminfo.powerWindowsLockE2e=true` locks the workstation (`LockWorkStation`) and
 *   waits up to 2 minutes for someone to unlock it.
 * - `-Dnucleus.systeminfo.powerWindowsSleepE2e=true` puts the machine to sleep for about 20 s,
 *   woken by a resume timer (wake timers must be allowed in the power plan).
 */
class WindowsPowerE2ETest {
    private val processes = mutableListOf<Process>()

    @AfterTest
    fun tearDown() {
        processes.forEach { it.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }
    }

    @Test
    fun `one-shot state is read without the monitor`() {
        if (Platform.Current != Platform.Windows) return
        val line = run("oneshot").single()

        // Unlocked while the tests run.
        assertTrue(STATE.matches(line), line)
        assertTrue(caps(line).containsAll(listOf("POWER_SOURCE", "BATTERY_LOW", "LOW_POWER_MODE", "SCREEN_LOCK")), line)
        assertTrue(caps(line).containsAll(listOf("SUSPEND_EVENTS", "SUSPEND_HANDLERS")), line)
        // The display state needs the monitor; shutdown belongs to window-runtime; no thermal API.
        val absent = caps(line).filter { it == "DISPLAY_STATE" || it.startsWith("SHUTDOWN") || it == "THERMAL_STATE" }
        assertTrue(absent.isEmpty(), line)
    }

    @Test
    fun `monitor starts with a complete state`() {
        if (Platform.Current != Platform.Windows) return
        val oneShot = run("oneshot").single()
        val (state, extra) = run("first")

        assertEquals(oneShot.substringBefore(" caps="), state.substringBefore(" caps="))
        assertEquals(caps(oneShot) + "DISPLAY_STATE", caps(state))
        assertEquals("DISPLAY true THERMAL null", extra)
    }

    @Test
    fun `start and stop cycles leave no thread nor handle behind`() {
        if (Platform.Current != Platform.Windows) return
        val lines = run("stress", "300", "1059")

        assertTrue("STRESSED" in lines, lines.toString())
        assertTrue("THREADS 0" in lines, lines.toString())
        val (before, after) =
            assertNotNull(lines.firstOrNull { it.startsWith("HANDLES ") }, lines.toString())
                .removePrefix("HANDLES ")
                .split(' ')
                .map(String::toInt)
        // The JVM opens a few handles of its own meanwhile; a leak per cycle would be hundreds.
        assertTrue(after - before < HANDLE_SLACK, "handles $before -> $after")
    }

    @Test
    fun `lock and unlock are reported`() {
        if (Platform.Current != Platform.Windows || !optIn("powerWindowsLockE2e")) return
        val probe = watch()
        assertTrue(probe.saw(Regex("STATE .* locked=false .*")), "not unlocked at start")
        ProcessBuilder("rundll32.exe", "user32.dll,LockWorkStation").start().waitFor()
        probe.await(Regex("STATE .* locked=true .*"))
        probe.await(Regex("STATE .* locked=false .*"), UNLOCK_TIMEOUT_MS)
    }

    @Test
    fun `sleep runs the handler first and reports the time slept`() {
        if (Platform.Current != Platform.Windows || !optIn("powerWindowsSleepE2e")) return
        val probe = watch()
        probe.send("suspend 800")
        probe.await(Regex("ack"))
        val sleeper =
            ProcessBuilder("powershell", "-NoProfile", "-EncodedCommand", encoded(SLEEP_SCRIPT))
                .redirectErrorStream(true)
                .start()
                .also(processes::add)
        val sleeperOutput = StringBuffer()
        thread(isDaemon = true) { sleeper.inputStream.bufferedReader().forEachLine { sleeperOutput.appendLine(it) } }
        runCatching { probe.await(Regex("EVENT Suspending"), SLEEP_TIMEOUT_MS) }
            .getOrElse { throw AssertionError("no suspend; sleep script printed: $sleeperOutput", it) }
        probe.await(Regex("HANDLER suspend begin"))
        probe.await(Regex("HANDLER suspend end"))
        val resumed = probe.await(Regex("EVENT Resumed \\d+"), SLEEP_TIMEOUT_MS)
        assertTrue(resumed.removePrefix("EVENT Resumed ").toLong() in SLEPT_RANGE_MS, resumed)
        sleeper.waitFor(SLEEP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    // -Command would need the script's quotes escaped for the Windows command line.
    private fun encoded(script: String): String =
        java.util.Base64
            .getEncoder()
            .encodeToString(script.toByteArray(Charsets.UTF_16LE))

    private fun optIn(name: String): Boolean = System.getProperty("nucleus.systeminfo.$name").toBoolean()

    private fun caps(line: String): Set<String> = line.substringAfter("caps=").split(',').toSet()

    private fun launch(vararg args: String): Process {
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val command = listOf(java, "-cp", System.getProperty("java.class.path"), PowerProbe::class.java.name) + args
        return ProcessBuilder(command)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
            .also(processes::add)
    }

    private fun run(vararg args: String): List<String> {
        val process = launch(*args)
        val lines = process.inputStream.bufferedReader().readLines()
        assertTrue(process.waitFor(RUN_TIMEOUT_S, TimeUnit.SECONDS), "probe ${args.toList()} hung")
        assertEquals(0, process.exitValue(), "probe ${args.toList()} exited abnormally: $lines")
        return lines
    }

    private fun watch(): Watch = Watch(launch("watch")).also { it.await(Regex("COLLECTING")) }

    private class Watch(
        private val process: Process,
    ) {
        private val lines = LinkedBlockingQueue<String>()
        private val seen = mutableListOf<String>()

        init {
            thread(isDaemon = true) { process.inputStream.bufferedReader().forEachLine(lines::put) }
        }

        // Whether a line already read (by an earlier await) matched.
        fun saw(pattern: Regex): Boolean = seen.any(pattern::matches)

        fun send(line: String) {
            process.outputStream.write("$line\n".toByteArray())
            process.outputStream.flush()
        }

        fun await(
            pattern: Regex,
            timeoutMs: Long = AWAIT_TIMEOUT_MS,
        ): String {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val left = deadline - System.currentTimeMillis()
                val line = if (left > 0) lines.poll(left, TimeUnit.MILLISECONDS) else null
                checkNotNull(line) { "no line matching $pattern; seen $seen" }
                seen += line
                if (pattern.matches(line)) return line
            }
        }
    }

    private companion object {
        val STATE = Regex("STATE (AC|BATTERY) batteryLow=(true|false) saver=(true|false) locked=false caps=.*")

        // The resume timer wakes it after 20 s, unless someone (or a USB device) wakes it first.
        val SLEPT_RANGE_MS = 1_000L..120_000L
        const val HANDLE_SLACK = 100
        const val RUN_TIMEOUT_S = 120L
        const val AWAIT_TIMEOUT_MS = 15_000L
        const val UNLOCK_TIMEOUT_MS = 120_000L
        const val SLEEP_TIMEOUT_MS = 180_000L

        // A resume timer 20 s ahead, then sleep. The timer lives as long as this PowerShell
        // process, which SetSuspendState blocks until the machine is back.
        val SLEEP_SCRIPT =
            """
            Add-Type -Namespace N -Name P -MemberDefinition '
              [DllImport("kernel32.dll")] public static extern IntPtr CreateWaitableTimer(IntPtr a, bool m, string n);
              [DllImport("kernel32.dll")] public static extern bool SetWaitableTimer(IntPtr t, ref long due, int period, IntPtr c, IntPtr a, bool resume);
              [DllImport("powrprof.dll", SetLastError = true)] public static extern bool SetSuspendState(bool hibernate, bool force, bool disableWake);
            '
            ${'$'}t = [N.P]::CreateWaitableTimer([IntPtr]::Zero, ${'$'}true, ${'$'}null)
            ${'$'}due = -200000000L
            [void][N.P]::SetWaitableTimer(${'$'}t, [ref]${'$'}due, 0, [IntPtr]::Zero, [IntPtr]::Zero, ${'$'}true)
            "suspend=" + [N.P]::SetSuspendState(${'$'}false, ${'$'}false, ${'$'}false)
            """.trimIndent()
    }
}
