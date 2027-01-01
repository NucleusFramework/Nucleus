package dev.nucleusframework.window.tao.popup

import java.util.ArrayDeque
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StandaloneFramePumpTest {
    @Test
    fun scheduleNeverRunsInline() {
        val probe = Probe()
        probe.pump.schedule()
        assertEquals(0, probe.renders)
        probe.drainPosted()
        assertEquals(1, probe.renders)
        assertTrue(probe.posted.isEmpty())
    }

    @Test
    fun nestedScheduleFromRenderDoesNotReenter() {
        val probe =
            Probe { p ->
                p.renders++
                if (p.renders == 1) {
                    p.pump.schedule()
                    assertEquals(1, p.renders)
                }
            }
        probe.pump.schedule()
        probe.drainPosted()
        assertEquals(2, probe.renders)
    }

    @Test
    fun schedulesCoalesce() {
        val probe = Probe()
        probe.pump.schedule()
        probe.pump.schedule()
        assertEquals(1, probe.posted.size)
        probe.drainPosted()
        assertEquals(1, probe.renders)
    }

    @Test
    fun scheduleAfterDisposeIsNoOp() {
        val probe = Probe()
        probe.pump.disposed = true
        probe.pump.schedule()
        assertTrue(probe.posted.isEmpty())
    }

    @Test
    fun disposedPostedFrameIsDropped() {
        val probe = Probe()
        probe.pump.schedule()
        probe.pump.disposed = true
        probe.drainPosted()
        assertEquals(0, probe.renders)
    }

    /**
     * In-memory pump: [post] records runnables
     * instead of touching [dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher].
     */
    private class Probe(
        onRender: (Probe) -> Unit = { it.renders++ },
    ) {
        val posted = ArrayDeque<Runnable>()
        var renders = 0
        val pump: StandaloneFramePump =
            StandaloneFramePump(
                post = { posted.addLast(it) },
            ) { onRender(this) }

        fun drainPosted() {
            while (posted.isNotEmpty()) posted.removeFirst().run()
        }
    }
}
