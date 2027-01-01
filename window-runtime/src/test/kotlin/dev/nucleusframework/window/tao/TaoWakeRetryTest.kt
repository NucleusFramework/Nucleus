package dev.nucleusframework.window.tao

import dev.nucleusframework.window.tao.dispatch.TaoWakeRetry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Advance one scheduler tick at a time, independently of native events and frames. */
class TaoWakeRetryTest {
    private val checks = ArrayDeque<Runnable>()
    private val warnings = mutableListOf<Int>()
    private var wakes = 0
    private var pending = true
    private val retry =
        TaoWakeRetry(
            schedule = { checks.addLast(it) },
            hasWork = { pending },
            wake = { wakes++ },
            warn = { warnings.add(it) },
        )

    @Test
    fun `a lost wake is retried until a pump drains the queue`() {
        retry.start()
        retry.arm()
        repeat(3) { tick() }
        assertEquals(3, wakes)

        retry.onPump()
        pending = false
        tick()
        assertTrue(checks.isEmpty())
        assertEquals(3, wakes)
    }

    @Test
    fun `a busy pump keeps its throttle and resets the stall count`() {
        retry.start()
        retry.arm()
        repeat(99) { tick() }
        repeat(10) {
            retry.onPump()
            repeat(100) { retry.arm() }
            tick()
        }
        assertEquals(99, wakes)
        assertTrue(warnings.isEmpty())

        repeat(700) { tick() }
        assertEquals(listOf(100, 700), warnings)
    }

    @Test
    fun `work arriving while the timer disarms still gets a retry`() {
        lateinit var timer: TaoWakeRetry
        timer =
            TaoWakeRetry(
                schedule = { checks.addLast(it) },
                hasWork = {
                    val waiting = pending
                    if (!waiting) {
                        pending = true
                        timer.arm()
                    }
                    waiting
                },
                wake = { wakes++ },
                warn = { error("Unexpected stall warning") },
            )
        timer.start()
        timer.arm()
        pending = false
        tick()
        tick()
        assertEquals(1, wakes)
    }

    @Test
    fun `stopping the loop cancels retries and restarting allows new ones`() {
        retry.arm()
        assertTrue(checks.isEmpty())
        retry.start()
        retry.arm()
        retry.stop()
        tick()
        assertTrue(checks.isEmpty())
        assertEquals(0, wakes)

        retry.start()
        retry.arm()
        tick()
        assertEquals(1, wakes)
    }

    private fun tick() {
        assertEquals(1, checks.size)
        checks.removeFirst().run()
    }
}
