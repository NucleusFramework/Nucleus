package dev.nucleusframework.tray

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TrayStateTest {
    @Test
    fun `a failed probe can recover independently of another icon`() =
        runTest {
            val state = TrayState()
            val other = TrayState()
            assertEquals(TrayAvailability.Initializing, state.availability.value)
            var attempts = 0
            val observer = launch { state.observe { ++attempts > 1 || error("panel restarting") } }
            runCurrent()
            assertEquals(TrayAvailability.Unavailable, state.availability.value)
            advanceTimeBy(250)
            runCurrent()
            assertEquals(TrayAvailability.Available, state.availability.value)
            assertEquals(TrayAvailability.Initializing, other.availability.value)
            state.report(TrayAvailability.Disposed)
            advanceTimeBy(500)
            assertTrue(observer.isCompleted)
            assertEquals(2, attempts)
        }

    @Test
    fun `a probe finishing after disposal cannot resurrect the tray`() =
        runTest {
            val state = TrayState()
            state.observe {
                state.report(TrayAvailability.Disposed)
                true
            }
            assertEquals(TrayAvailability.Disposed, state.availability.value)
        }
}
