package dev.nucleusframework.window.tao

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GraphicsRecoveryTest {
    @Test
    fun `hosts release graphics before the shared display resets`() {
        val events = mutableListOf<String>()
        val hosts = listOf(Renderer("window", events), Renderer("panel", events))

        val rebuilt =
            rebuildGraphicsAfterReset(hosts) {
                events += "reset"
                true
            }

        assertTrue(rebuilt)
        assertEquals(
            listOf(
                "stop window",
                "stop panel",
                "release window",
                "release panel",
                "reset",
                "rebuild window",
                "rebuild panel",
            ),
            events,
        )
    }

    @Test
    fun `an unsupported host prevents teardown of every renderer`() {
        val events = mutableListOf<String>()
        val hosts = listOf(Renderer("window", events), Renderer("panel", events, canRecover = false))

        val rebuilt =
            rebuildGraphicsAfterReset(hosts) {
                events += "reset"
                true
            }

        assertFalse(rebuilt)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `renderers stay stopped if the display reset fails`() {
        val events = mutableListOf<String>()
        val hosts = listOf(Renderer("panel", events))

        val rebuilt =
            rebuildGraphicsAfterReset(hosts) {
                events += "reset"
                false
            }

        assertFalse(rebuilt)
        assertEquals(listOf("stop panel", "release panel", "reset"), events)
    }

    private class Renderer(
        private val name: String,
        private val events: MutableList<String>,
        private val canRecover: Boolean = true,
    ) : GraphicsRecoveryHost {
        override fun canRecoverGraphics(): Boolean = canRecover

        override fun stopGraphics() {
            events += "stop $name"
        }

        override fun releaseGraphics(): () -> Unit {
            events += "release $name"
            return { events += "rebuild $name" }
        }

        override fun resumeGraphics() {
            events += "resume $name"
        }
    }
}
