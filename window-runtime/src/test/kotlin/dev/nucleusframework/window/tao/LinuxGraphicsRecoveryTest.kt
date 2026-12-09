package dev.nucleusframework.window.tao

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinuxGraphicsRecoveryTest {
    private val queue = ArrayDeque<() -> Unit>()
    private var nowNanos = 0L
    private val results = mutableListOf<Boolean>()

    @BeforeTest
    fun setUp() {
        LinuxGraphicsRecovery.resetForTest()
        TaoApplication.resetGraphicsDeviceLoss()
        LinuxGraphicsRecovery.post = { queue.addLast(it) }
        // A retry runs at once on the queue, as if its delay elapsed.
        LinuxGraphicsRecovery.postDelayed = { millis, block ->
            queue.addLast {
                nowNanos += millis * NANOS_PER_MILLI
                block()
            }
        }
        LinuxGraphicsRecovery.nanoTime = { nowNanos }
        TaoApplication.onGraphicsDeviceLost { results += it }
    }

    @AfterTest
    fun tearDown() {
        LinuxGraphicsRecovery.resetForTest()
        TaoApplication.resetGraphicsDeviceLoss()
    }

    private fun drain() {
        var guard = 0
        while (queue.isNotEmpty()) {
            check(++guard < MAX_TASKS) { "the recovery never settles" }
            queue.removeFirst()()
        }
    }

    @Test
    fun `one loss rebuilds every renderer and reports once`() {
        val events = mutableListOf<String>()
        val window = Renderer("window", events)
        val popup = Renderer("popup", events)
        LinuxGraphicsRecovery.register(window)
        LinuxGraphicsRecovery.register(popup)

        LinuxGraphicsRecovery.deviceLost(window, GL_GUILTY_CONTEXT_RESET)
        drain()

        assertEquals(listOf(true), results)
        assertEquals(
            listOf(
                "stop window",
                "stop window",
                "stop popup",
                "release window",
                "release popup",
                "rebuild window",
                "resume window",
                "rebuild popup",
                "resume popup",
            ),
            events,
        )
    }

    @Test
    fun `a renderer whose rebuild fails is retried until the driver is back`() {
        val events = mutableListOf<String>()
        val window = Renderer("window", events, failingRebuilds = 3)
        LinuxGraphicsRecovery.register(window)

        LinuxGraphicsRecovery.deviceLost(window, GL_GUILTY_CONTEXT_RESET)
        drain()

        assertEquals(listOf(true), results)
        assertEquals(4, events.count { it == "rebuild window" })
        assertEquals(1, events.count { it == "resume window" })
    }

    @Test
    fun `a renderer that never comes back is reported unrecovered after the timeout`() {
        val events = mutableListOf<String>()
        val window = Renderer("window", events, failingRebuilds = Int.MAX_VALUE)
        LinuxGraphicsRecovery.register(window)

        LinuxGraphicsRecovery.deviceLost(window, GL_GUILTY_CONTEXT_RESET)
        drain()

        assertEquals(listOf(false), results)
        assertTrue("resume window" !in events)
        // A failed device stays failed: later losses are not reported again.
        LinuxGraphicsRecovery.deviceLost(window, GL_GUILTY_CONTEXT_RESET)
        drain()
        assertEquals(listOf(false), results)
    }

    @Test
    fun `a renderer lost again during the attempt is rebuilt again within the same report`() {
        val events = mutableListOf<String>()
        val window = Renderer("window", events, failingRebuilds = 1)
        val popup = Renderer("popup", events)
        LinuxGraphicsRecovery.register(window)
        LinuxGraphicsRecovery.register(popup)
        // The popup's fresh context is lost too while the window still waits for its retry.
        popup.onResume = {
            if (events.count { it == "resume popup" } ==
                1
            ) {
                LinuxGraphicsRecovery.deviceLost(popup, GL_UNKNOWN_CONTEXT_RESET)
            }
        }

        LinuxGraphicsRecovery.deviceLost(window, GL_GUILTY_CONTEXT_RESET)
        drain()

        assertEquals(listOf(true), results)
        assertEquals(2, events.count { it == "release popup" })
        assertEquals(2, events.count { it == "resume popup" })
    }

    @Test
    fun `a renderer that goes away mid-attempt does not hold the recovery`() {
        val events = mutableListOf<String>()
        val window = Renderer("window", events)
        val closing = Renderer("closing", events, failingRebuilds = Int.MAX_VALUE)
        LinuxGraphicsRecovery.register(window)
        LinuxGraphicsRecovery.register(closing)
        closing.onRebuildFailure = { LinuxGraphicsRecovery.unregister(closing) }

        LinuxGraphicsRecovery.deviceLost(window, GL_GUILTY_CONTEXT_RESET)
        drain()

        assertEquals(listOf(true), results)
    }

    @Test
    fun `repeated losses in a short time give up`() {
        val events = mutableListOf<String>()
        val window = Renderer("window", events)
        LinuxGraphicsRecovery.register(window)

        repeat(MAX_LOSSES + 1) {
            LinuxGraphicsRecovery.deviceLost(window, GL_GUILTY_CONTEXT_RESET)
            drain()
            nowNanos += ONE_SECOND_NANOS
        }

        assertEquals(List(MAX_LOSSES) { true } + false, results)
    }

    @Test
    fun `losses far apart keep recovering`() {
        val events = mutableListOf<String>()
        val window = Renderer("window", events)
        LinuxGraphicsRecovery.register(window)

        repeat(MAX_LOSSES * 2) {
            LinuxGraphicsRecovery.deviceLost(window, GL_GUILTY_CONTEXT_RESET)
            drain()
            nowNanos += TEN_MINUTES_NANOS
        }

        assertEquals(List(MAX_LOSSES * 2) { true }, results)
    }

    private class Renderer(
        private val name: String,
        private val events: MutableList<String>,
        private var failingRebuilds: Int = 0,
    ) : GraphicsRecoveryHost {
        var onResume: () -> Unit = {}
        var onRebuildFailure: () -> Unit = {}

        override fun canRecoverGraphics(): Boolean = true

        override fun stopGraphics() {
            events += "stop $name"
        }

        override fun releaseGraphics(): () -> Unit {
            events += "release $name"
            return {
                events += "rebuild $name"
                if (failingRebuilds > 0) {
                    failingRebuilds--
                    onRebuildFailure()
                    error("driver not back")
                }
            }
        }

        override fun resumeGraphics() {
            events += "resume $name"
            onResume()
        }
    }

    private companion object {
        const val GL_GUILTY_CONTEXT_RESET = 0x8253
        const val GL_UNKNOWN_CONTEXT_RESET = 0x8255
        const val MAX_LOSSES = 5
        const val MAX_TASKS = 10_000
        const val NANOS_PER_MILLI = 1_000_000L
        const val ONE_SECOND_NANOS = 1_000_000_000L
        const val TEN_MINUTES_NANOS = 600_000_000_000L
    }
}
