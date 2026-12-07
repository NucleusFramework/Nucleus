package dev.nucleusframework.systeminfo

import dev.nucleusframework.core.runtime.Platform
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// A plain JVM has no NSApp: no shutdown events nor display state (they need AppKit's run loop).
private const val HEADLESS_CAPS =
    "BATTERY_LOW,LOW_POWER_MODE,POWER_SOURCE,SCREEN_LOCK,SUSPEND_EVENTS,SUSPEND_HANDLERS,THERMAL_STATE"

/**
 * The macOS power monitor end to end: the real library in a child JVM ([PowerProbe]), so a native
 * crash (a callback outliving its generation) fails the test instead of the runner. Real sleep,
 * Low Power Mode and logout need the machine itself and are checked with the Lab probe
 * `system.power`.
 */
class MacOsPowerE2ETest {
    private val harness = PowerBusHarness()
    private val processes = mutableListOf<Process>()

    @AfterTest
    fun tearDown() {
        processes.forEach { it.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }
    }

    @Test
    fun `the monitor starts with the one-shot state and reports what a headless JVM can know`() {
        if (Platform.Current != Platform.MacOS) return
        val probe = watch()
        val first = probe.await("STATE .*").removePrefix("STATE ")
        probe.command("state")
        assertEquals("ONESHOT STATE $first", probe.await("ONESHOT .*"))

        val bool = "(true|false)"
        val expected = Regex("(AC|BATTERY) batteryLow=$bool saver=$bool locked=$bool caps=$HEADLESS_CAPS")
        assertTrue(first.matches(expected), first)
        probe.command("detail")
        probe.await("DETAIL display=null thermal=(NOMINAL|FAIR|SERIOUS|CRITICAL)")
        probe.quit()
    }

    @Test
    fun `handlers come and go without restarting a shared monitor or leaving a thread`() {
        if (Platform.Current != Platform.MacOS) return
        val probe = watch()
        probe.await("STATE .*")
        probe.command("suspend 10")
        probe.command("shutdown 10")
        probe.command("suspend-self-close")
        probe.command("threads")
        probe.await("THREADS 1")
        probe.command("close")
        probe.command("stop")
        // The detached thread ends on its own once its loop wakes up.
        val deadline = System.currentTimeMillis() + COMMAND_TIMEOUT_MS
        var threads: String
        do {
            probe.command("threads")
            threads = probe.await("THREADS \\d+")
            if (threads != "THREADS 0") Thread.sleep(50)
        } while (threads != "THREADS 0" && System.currentTimeMillis() < deadline)
        assertEquals("THREADS 0", threads)
        probe.quit()
    }

    @Test
    fun `hundreds of generations leave no monitor thread behind`() {
        if (Platform.Current != Platform.MacOS) return
        val child = start("stress", "300")
        child.await("STRESSED", STRESS_TIMEOUT_MS)
        child.await("THREADS 0", STRESS_TIMEOUT_MS)
        assertTrue(child.process.waitFor(30, TimeUnit.SECONDS))
        assertEquals(0, child.process.exitValue())
    }

    /**
     * Posts the screen-lock notifications loginwindow sends, system-wide: other apps see them too,
     * hence opt-in (`-Dnucleus.systeminfo.powerMacNotifications=true`).
     */
    @Test
    fun `the lock notifications reach the monitor`() {
        if (Platform.Current != Platform.MacOS) return
        if (!System.getProperty("nucleus.systeminfo.powerMacNotifications").toBoolean()) return
        val probe = watch()
        probe.await("STATE .* locked=false .*")
        post("com.apple.screenIsLocked")
        probe.await("STATE .* locked=true .*")
        post("com.apple.screenIsUnlocked")
        probe.await("STATE .* locked=false .*")
        post("com.apple.screenIsUnlocked")
        assertNull(probe.child.poll(Regex("STATE .*"), 700), "identical states must not be emitted")
        probe.quit()
    }

    private fun post(name: String) {
        val script =
            "ObjC.import('Foundation'); $.NSDistributedNotificationCenter.defaultCenter" +
                ".postNotificationNameObjectUserInfoDeliverImmediately('$name', $(), $(), true)"
        val process = ProcessBuilder("osascript", "-l", "JavaScript", "-e", script).inheritIO().start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0, "osascript failed")
    }

    private inner class Watch(
        val child: PowerBusHarness.Child,
    ) {
        fun await(pattern: String): String = child.await(pattern, COMMAND_TIMEOUT_MS)

        fun command(line: String) {
            child.send(line)
            child.await("ack", COMMAND_TIMEOUT_MS)
        }

        fun quit() {
            child.send("quit")
            assertTrue(child.process.waitFor(10, TimeUnit.SECONDS), "probe did not quit")
            assertEquals(0, child.process.exitValue())
        }
    }

    private fun watch(): Watch = Watch(start("watch")).also { it.child.await("COLLECTING", COMMAND_TIMEOUT_MS) }

    private fun start(vararg args: String): PowerBusHarness.Child {
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val command = listOf(java, "-cp", System.getProperty("java.class.path"), PowerProbe::class.java.name) + args
        val process =
            ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
                .also(processes::add)
        return harness.Child(process, "mac-power")
    }

    private companion object {
        const val COMMAND_TIMEOUT_MS = 10_000L
        const val STRESS_TIMEOUT_MS = 120_000L
    }
}
