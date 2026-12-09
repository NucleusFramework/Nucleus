package dev.nucleusframework.lab.probes.system.power

import dev.nucleusframework.lab.core.mvi.unjudgedDelivery
import dev.nucleusframework.systeminfo.model.PowerEvent
import dev.nucleusframework.systeminfo.model.PowerSource
import dev.nucleusframework.systeminfo.model.PowerState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PowerContractTest {
    private val ac = PowerState(PowerSource.AC, false, false, false, null, null, emptySet())

    @Test
    fun `events read with the time slept`() {
        assertEquals("Suspending", PowerEvent.Suspending.describe())
        assertEquals("Resumed after 2 h 07 min", PowerEvent.Resumed(7_620_000).describe())
        assertEquals("Resumed after 3 min 05 s", PowerEvent.Resumed(185_000).describe())
        assertEquals("Resumed after 850 ms", PowerEvent.Resumed(850).describe())
        assertEquals("Resumed, duration unknown", PowerEvent.Resumed(null).describe())
        assertEquals("ShutdownCancelled", PowerEvent.ShutdownCancelled.describe())
    }

    @Test
    fun `an unknown flag says so instead of reading false`() {
        assertEquals("unknown here", flag(null))
        assertEquals("yes", flag(true))
        assertEquals("no", flag(false))
    }

    @Test
    fun `stopping the watch drops the live state and keeps the log and the handlers`() {
        val state =
            listOf(
                PowerProbeEvent.Watching(true),
                PowerProbeEvent.StateChanged(ac),
                PowerProbeEvent.HandlerArmed(HandlerKind.Suspend, true),
                PowerProbeEvent.Delivered(unjudgedDelivery("Suspending")),
                PowerProbeEvent.Watching(false),
            ).fold(PowerProbeState(), PowerReducer::reduce)
        assertFalse(state.watching)
        assertNull(state.state)
        assertTrue(state.suspendHandler)
        assertFalse(state.shutdownHandler)
        assertEquals(listOf("Suspending"), state.deliveries.map { it.what })
    }
}
