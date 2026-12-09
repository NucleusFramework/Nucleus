package dev.nucleusframework.window.tao

import dev.nucleusframework.window.tao.dispatch.DelayScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A cancelled `delay` / `withTimeout` on `Dispatchers.Main` must leave [DelayScheduler]'s queue at once: a cancelled
 * far-deadline delay on `Dispatchers.Main` would otherwise stay queued forever.
 *
 * The test disposes timeouts as far out as `RectManagerEdtGuard`'s pinned deadline (`Long.MAX_VALUE / 1024` ms).
 * Stock Compose never sends RectManager's `postDelayed` here (it runs on skiko's Swing dispatcher), but an app
 * that re-arms and cancels such a delay on every frame on `Dispatchers.Main` kept every one of them until then.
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

        /** As far out as `RectManagerEdtGuard.INERT_DEADLINE_MILLIS`. */
        const val UNREACHABLE_DEADLINE_MILLIS = Long.MAX_VALUE / 1024
    }
}
