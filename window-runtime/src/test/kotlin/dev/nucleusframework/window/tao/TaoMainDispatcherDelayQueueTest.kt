package dev.nucleusframework.window.tao

import dev.nucleusframework.window.tao.dispatch.DelayScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A cancelled `delay` / `withTimeout` on `Dispatchers.Main` must leave [DelayScheduler]'s queue at once.
 *
 * `RectManagerEdtGuard` pins Compose's RectManager debounce deadline to `Long.MAX_VALUE / 1024` ms, and RectManager
 * re-arms (`postDelayed`, i.e. a `Dispatchers.Main` timeout) and cancels that dispatch on every layout pass. While
 * the scheduler kept cancelled tasks until their deadline, none of them ever left: about a thousand a second in an
 * idle window, 3.2 million (over 200 MB) after a few hours, then `OutOfMemoryError`.
 */
class TaoMainDispatcherDelayQueueTest {
    @Test
    fun `cancelled far-deadline timeouts do not stay queued`() {
        val before = DelayScheduler.queuedTaskCount
        val worker =
            Thread {
                runBlocking {
                    withContext(Dispatchers.Main) {
                        repeat(TIMEOUTS) {
                            // Completes at once: the timeout is disposed, like RectManager's cancelled dispatch.
                            withTimeout(UNREACHABLE_DEADLINE_MILLIS) { }
                        }
                    }
                }
            }
        worker.isDaemon = true
        worker.start()
        worker.join(30_000)
        assertTrue(!worker.isAlive, "the timeouts did not complete")
        val grown = DelayScheduler.queuedTaskCount - before
        assertTrue(grown < TIMEOUTS / 100, "$grown of $TIMEOUTS cancelled timeouts are still queued")
    }

    private companion object {
        const val TIMEOUTS = 10_000

        /** `RectManagerEdtGuard.INERT_DEADLINE_MILLIS`. */
        const val UNREACHABLE_DEADLINE_MILLIS = Long.MAX_VALUE / 1024
    }
}
