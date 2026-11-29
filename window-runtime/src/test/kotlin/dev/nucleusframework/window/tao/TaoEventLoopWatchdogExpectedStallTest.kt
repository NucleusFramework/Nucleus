package dev.nucleusframework.window.tao

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val POLL_MS = 1L
private const val OS_THRESHOLD_MS = 1_000L

/** Well inside the threshold: long enough for hundreds of samples at [POLL_MS]. */
private const val INSIDE_THRESHOLD_MS = 300L
private const val REPORT_TIMEOUT_MS = 10_000L

/**
 * The hung flag an `expectUnresponsive` scope leaves behind (#643).
 *
 * `IsHungAppWindow` stays true until the loop next retrieves a message, so a
 * sample landing after the scope closed but before the loop pumped again read
 * the declared stall as a new one — reported with a duration of 0 ms once the
 * grace is 0 (headful watchdog monkey). The fake probe here stays hung across
 * the scope's end, which is that gap held open.
 */
class TaoEventLoopWatchdogExpectedStallTest {
    @AfterTest
    fun tearDown() {
        TaoEventLoopWatchdog.stop()
        WatchdogTestHooks.reset()
        System.clearProperty("nucleus.tao.watchdogGraceMs")
        System.clearProperty("nucleus.tao.watchdog")
    }

    @Test
    fun `the hung flag a closed scope leaves behind is not reported, a freeze that outlasts it is`() {
        WatchdogTestHooks.probe = { true }
        WatchdogTestHooks.pollIntervalMs = POLL_MS
        WatchdogTestHooks.osHungThresholdMs = OS_THRESHOLD_MS
        System.setProperty("nucleus.tao.watchdogGraceMs", "0")
        System.setProperty("nucleus.tao.watchdog", "true")

        TaoEventLoopWatchdog.start()
        TaoEventLoopWatchdog.registerWindow(WINDOW)

        TaoEventLoopWatchdog.beginExpectedStall()
        Thread.sleep(INSIDE_THRESHOLD_MS)
        val scopeEnd = System.nanoTime()
        TaoEventLoopWatchdog.endExpectedStall()

        // The loop has not pumped since the scope closed: the flag is the
        // scope's, not a new freeze.
        Thread.sleep(INSIDE_THRESHOLD_MS)
        assertEquals(0, WatchdogTestHooks.stallsProduced.get(), "the scope's leftover hung flag was reported")

        // Still hung past the OS threshold: the loop really is frozen after the
        // scope, and that must still be reported — timed from the scope's end.
        val deadline = System.nanoTime() + REPORT_TIMEOUT_MS * NANOS_PER_MS
        while (WatchdogTestHooks.stallsProduced.get() == 0 && System.nanoTime() < deadline) Thread.sleep(POLL_MS)
        val reportedAfterMs = (System.nanoTime() - scopeEnd) / NANOS_PER_MS
        assertEquals(1, WatchdogTestHooks.stallsProduced.get(), "a freeze outlasting the scope was not reported")
        assertTrue(reportedAfterMs >= OS_THRESHOLD_MS, "reported ${reportedAfterMs}ms after the scope closed")
    }

    private companion object {
        const val WINDOW = 1L
        const val NANOS_PER_MS = 1_000_000L
    }
}
