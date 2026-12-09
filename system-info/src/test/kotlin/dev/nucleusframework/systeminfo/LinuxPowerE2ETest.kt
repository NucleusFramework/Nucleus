package dev.nucleusframework.systeminfo

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val FULL_CAPS =
    "BATTERY_LOW,LOW_POWER_MODE,POWER_SOURCE,SCREEN_LOCK,SHUTDOWN_EVENTS,SHUTDOWN_HANDLERS,SUSPEND_EVENTS,SUSPEND_HANDLERS"

/**
 * The Linux power monitor end to end: the real native library in a child JVM, against fake
 * logind / UPower / power-profiles-daemon / portals on a private bus (see [PowerBusHarness]).
 */
class LinuxPowerE2ETest {
    private val harness = PowerBusHarness()

    @AfterTest
    fun tearDown() = harness.close()

    @Test
    fun `initial state reads every service, then each change once`() {
        if (!harness.start()) return
        val fake = harness.services("login1,upower,ppd")
        val probe = harness.watch()

        probe.child.await("STATE AC batteryLow=false saver=false locked=false caps=$FULL_CAPS")
        fake.command("battery 1")
        probe.child.await("STATE BATTERY batteryLow=false .*")
        // A burst of identical notifications re-reads everything and publishes nothing.
        fake.command("burst 50")
        fake.command("warning 3")
        probe.child.await("STATE BATTERY batteryLow=true .*")
        fake.command("present 0")
        probe.child.await("STATE BATTERY batteryLow=false .*")
        fake.command("profile power-saver")
        probe.child.await("STATE BATTERY batteryLow=false saver=true .*")
        fake.command("locked 1")
        probe.child.await("STATE BATTERY batteryLow=false saver=true locked=true .*")
        fake.command("burst 50")
        assertNull(probe.child.poll(Regex("STATE .*"), 700), "identical states must not be emitted")
    }

    @Test
    fun `the older power-profiles name is read when the new one is missing`() {
        if (!harness.start()) return
        val fake = harness.services("ppd-old")
        val probe = harness.watch()

        probe.child.await("STATE UNKNOWN batteryLow=null saver=false locked=null caps=LOW_POWER_MODE")
        fake.command("profile power-saver")
        probe.child.await("STATE UNKNOWN batteryLow=null saver=true .*")
    }

    @Test
    fun `no service reports an unknown state and no capability`() {
        if (!harness.start()) return
        val probe = harness.watch()
        probe.child.await("STATE UNKNOWN batteryLow=null saver=null locked=null caps=")
        probe.command("state")
        probe.child.await("ONESHOT STATE UNKNOWN batteryLow=null saver=null locked=null caps=")
    }

    @Test
    fun `the one-shot read matches the monitor`() {
        if (!harness.start()) return
        val fake = harness.services("login1,upower,ppd")
        fake.command("battery 1")
        fake.command("locked 1")
        val oneshot = harness.probe("oneshot")
        oneshot.await("STATE BATTERY batteryLow=false saver=false locked=true caps=$FULL_CAPS")
    }

    @Test
    fun `the user's display session is used when the process has none`() {
        if (!harness.start()) return
        val fake = harness.services("login1", "usersession")
        val probe = harness.watch()
        probe.child.await("STATE UNKNOWN .* locked=false .*SCREEN_LOCK.*")
        fake.command("locked 1")
        probe.child.await("STATE UNKNOWN .* locked=true .*")
    }

    @Test
    fun `without any session the lock is unknown`() {
        if (!harness.start()) return
        harness.services("login1", "nosession")
        val probe = harness.watch()
        val state = probe.child.await("STATE .*")
        assertTrue("locked=null" in state && "SCREEN_LOCK" !in state, state)
    }

    @Test
    fun `a suspend handler holds a delay inhibitor and logind waits for it`() {
        if (!harness.start()) return
        val fake = harness.services("login1")
        val probe = harness.watch()
        probe.child.await("STATE .*")
        assertEquals("sleep=0 shutdown=0", fake.inhibitors(), "no handler, no inhibitor")

        probe.command("suspend 300")
        fake.child.await("NOTE inhibit sleep delay who=.*")
        assertEquals("sleep=1 shutdown=0", fake.inhibitors())

        fake.command("sleep 1")
        probe.child.await("EVENT Suspending")
        probe.child.await("HANDLER suspend begin")
        probe.child.await("HANDLER suspend end")
        val released = fake.value("released sleep 5000").toLong()
        assertTrue(released in 300..2_000, "released after $released ms")
        assertEquals("sleep=0 shutdown=0", fake.inhibitors(), "released during the sleep")

        fake.command("sleep 0")
        val resumed = probe.child.await("EVENT Resumed .*")
        assertTrue(resumed.removePrefix("EVENT Resumed ").toLong() >= 0, resumed)
        fake.child.await("NOTE inhibit sleep delay .*")
        assertEquals("sleep=1 shutdown=0", fake.inhibitors(), "taken again after the resume")

        probe.command("close")
        fake.awaitInhibitors("sleep=0 shutdown=0")
    }

    @Test
    fun `a slow handler is cut at logind's delay minus the margin`() {
        if (!harness.start()) return
        val fake = harness.services("login1")
        fake.command("delay 1500000")
        val probe = harness.watch()
        probe.child.await("STATE .*")
        probe.command("suspend 10000")
        fake.child.await("NOTE inhibit sleep .*")

        fake.command("sleep 1")
        val released = fake.value("released sleep 5000").toLong()
        assertTrue(released in 900..1_600, "1.5 s delay - 0.5 s margin, released after $released ms")
        assertNull(probe.child.poll(Regex("HANDLER suspend end"), 100))
    }

    @Test
    fun `a failing handler releases at once`() {
        if (!harness.start()) return
        val fake = harness.services("login1")
        val probe = harness.watch()
        probe.child.await("STATE .*")
        probe.command("suspend-throw")
        fake.child.await("NOTE inhibit sleep .*")
        fake.command("sleep 1")
        val released = fake.value("released sleep 5000").toLong()
        assertTrue(released < 500, "released after $released ms")
    }

    @Test
    fun `a handler closing itself during the sleep neither deadlocks nor keeps the inhibitor`() {
        if (!harness.start()) return
        val fake = harness.services("login1")
        val probe = harness.watch()
        probe.child.await("STATE .*")
        probe.command("suspend-self-close")
        fake.child.await("NOTE inhibit sleep .*")
        fake.command("sleep 1")
        probe.child.await("HANDLER suspend self-close")
        val released = fake.value("released sleep 5000").toLong()
        assertTrue(released < 1_000, "released after $released ms")
        fake.command("sleep 0")
        probe.child.await("EVENT Resumed .*")
        assertEquals("sleep=0 shutdown=0", fake.inhibitors(), "the handler is gone: no new inhibitor")
        probe.command("threads")
        probe.child.await("THREADS 1")
    }

    @Test
    fun `logind's denial of the inhibitor still delivers the events and runs the handler`() {
        if (!harness.start()) return
        val fake = harness.services("login1", "deny-inhibit")
        val probe = harness.watch()
        probe.child.await("STATE .*")
        probe.command("suspend 50")
        fake.command("sleep 1")
        probe.child.await("EVENT Suspending")
        probe.child.await("HANDLER suspend begin")
        fake.command("sleep 0")
        probe.child.await("EVENT Resumed .*")
    }

    @Test
    fun `shutdown handlers run before PrepareForShutdown and a cancel is reported`() {
        if (!harness.start()) return
        val fake = harness.services("login1")
        val probe = harness.watch()
        probe.child.await("STATE .*")
        probe.command("shutdown 200")
        fake.child.await("NOTE inhibit shutdown delay .*")

        fake.command("shutdown 1")
        probe.child.await("EVENT ShuttingDown")
        probe.child.await("HANDLER shutdown end")
        val released = fake.value("released shutdown 5000").toLong()
        assertTrue(released in 200..2_000, "released after $released ms")
        // Announced once even if repeated.
        fake.command("shutdown 1")
        assertNull(probe.child.poll(Regex("EVENT ShuttingDown"), 500))

        fake.command("shutdown 0")
        probe.child.await("EVENT ShutdownCancelled")
        fake.child.await("NOTE inhibit shutdown .*")
        assertEquals("sleep=0 shutdown=1", fake.inhibitors())
    }

    @Test
    fun `a logind restart takes the inhibitor again`() {
        if (!harness.start()) return
        val fake = harness.services("login1")
        val probe = harness.watch()
        probe.child.await("STATE .*")
        probe.command("suspend 10")
        fake.child.await("NOTE inhibit sleep .*")
        fake.command("drop org.freedesktop.login1")
        fake.awaitInhibitors("sleep=0 shutdown=0")
        fake.command("own org.freedesktop.login1")
        fake.child.await("NOTE inhibit sleep .*")
        fake.awaitInhibitors("sleep=1 shutdown=0")
    }

    @Test
    fun `a logind restart in the middle of a sleep ends the episode`() {
        if (!harness.start()) return
        val fake = harness.services("login1")
        val probe = harness.watch()
        probe.child.await("STATE .*")
        probe.command("suspend 10")
        fake.child.await("NOTE inhibit sleep .*")
        fake.command("sleep 1")
        probe.child.await("EVENT Suspending")
        fake.awaitInhibitors("sleep=0 shutdown=0")
        // The old logind dies before its PrepareForSleep(false): the new one has no sleep pending.
        fake.command("drop org.freedesktop.login1")
        fake.command("own org.freedesktop.login1")
        probe.child.await("EVENT Resumed null")
        fake.awaitInhibitors("sleep=1 shutdown=0")
    }

    @Test
    fun `inside a Flatpak the portals give the profile, the lock and the logout query`() {
        if (!harness.start()) return
        val fake = harness.services("portal-profile,portal-inhibit,ppd")
        val probe = harness.watch(sandboxed = true)
        fake.child.await("NOTE monitor .*")
        // The portal first: the daemon says balanced, the portal is what counts.
        fake.command("profile power-saver")
        fake.command("portal-state 0 1")
        probe.child.await("STATE UNKNOWN batteryLow=null saver=false locked=false .*SHUTDOWN_HANDLERS.*")
        fake.command("saver 1")
        probe.child.await("STATE UNKNOWN batteryLow=null saver=true locked=false .*")
        fake.command("portal-state 1 1")
        probe.child.await("STATE .* locked=true .*")

        probe.command("shutdown 300")
        fake.command("portal-state 1 2")
        probe.child.await("EVENT ShuttingDown")
        probe.child.await("HANDLER shutdown end")
        // The answer comes after the handlers, never before.
        fake.child.await("NOTE query-end-response .*")
        fake.command("portal-state 0 1")
        probe.child.await("EVENT ShutdownCancelled")

        probe.command("stop")
        probe.command("close")
        fake.child.await("NOTE session-closed .*")
    }

    @Test
    fun `the logout query is answered at once without handlers`() {
        if (!harness.start()) return
        val fake = harness.services("portal-inhibit")
        val probe = harness.watch(sandboxed = true)
        fake.child.await("NOTE monitor .*")
        fake.command("portal-state 0 1")
        probe.child.await("STATE .*")
        val before = System.nanoTime()
        fake.command("portal-state 0 2")
        fake.child.await("NOTE query-end-response .*")
        val ms = (System.nanoTime() - before) / 1_000_000
        assertTrue(ms < 1_000, "answered after $ms ms")
        probe.child.await("EVENT ShuttingDown")
    }

    @Test
    fun `a refused portal monitor leaves the lock and the logout out`() {
        if (!harness.start()) return
        harness.services("portal-inhibit", "portal-deny")
        val probe = harness.watch(sandboxed = true)
        val state = probe.child.await("STATE .*")
        assertTrue("SHUTDOWN" !in state && "locked=null" in state, state)
    }

    @Test
    fun `start and stop cycles leave no thread and no inhibitor behind`() {
        if (!harness.start()) return
        val fake = harness.services(PowerBusHarness.ALL)
        val stress = harness.probe("stress", "300", "1")
        stress.await("STRESSED", 120_000)
        stress.await("THREADS 0", 10_000)
        // No inhibitor fd, eventfd or bus socket left behind by 300 monitor generations.
        stress.await("FDS (0|-\\d+) \\{\\}", 1_000)
        // A Close that timed out on a loaded runner still lands: wait for it, do not sample once
        // (this read "sessions=1" on CI).
        fake.awaitInhibitors("sleep=0 shutdown=0")
        fake.awaitValue("portal-open", "requests=0 sessions=0") { "every portal monitor closed" }
    }

    // A portal too slow to reply to CreateMonitor within the call timeout still creates the
    // monitor: it must stay pending and be closed by stop(), or it outlives the generation (the
    // stress test above failed on loaded CI runners with "sessions=1").
    @Test
    fun `a CreateMonitor reply past the call timeout still leaves no monitor behind`() {
        if (!harness.start()) return
        val fake = harness.services("portal-inhibit", "create-delay=2500")
        val probe = harness.watch(sandboxed = true)
        probe.child.await("STATE .*")
        fake.child.await("NOTE monitor .*")
        probe.command("stop")
        fake.child.await("NOTE session-closed .*")
        assertEquals("requests=0 sessions=0", fake.value("portal-open"))
    }

    @Test
    fun `a monitor stopped before the portal answered cancels its request`() {
        if (!harness.start()) return
        val fake = harness.services("portal-inhibit", "response-delay=800")
        val probe = harness.watch(sandboxed = true)
        probe.child.await("STATE .*")
        probe.command("stop")
        fake.child.await("NOTE request-closed .*")
        Thread.sleep(1_000)
        assertEquals("requests=0 sessions=0", fake.value("portal-open"))
    }
}
