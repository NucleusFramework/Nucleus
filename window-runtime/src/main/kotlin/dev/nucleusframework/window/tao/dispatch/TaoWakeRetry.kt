package dev.nucleusframework.window.tao.dispatch

import java.util.concurrent.atomic.AtomicBoolean

/**
 * A native wake can be consumed by a nested modal loop without a corresponding
 * pump. Keep one delayed check outstanding while the queue waits. Only the
 * event loop drains work, even if several consecutive wakes are lost.
 *
 * [schedule] runs checks serially on the pump scheduler. Only the loop thread
 * records progress, while any dispatching thread can [arm] the first check.
 */
internal class TaoWakeRetry(
    private val schedule: (Runnable) -> Unit,
    private val hasWork: () -> Boolean,
    private val wake: () -> Unit,
    private val warn: (Int) -> Unit,
) {
    private val armed = AtomicBoolean()

    @Volatile
    private var running = false

    @Volatile
    private var pumps = 0L

    fun start() {
        pumps++
        running = true
    }

    fun stop() {
        running = false
    }

    fun onPump() {
        pumps++
    }

    fun arm() {
        if (running && !armed.get() && armed.compareAndSet(false, true)) scheduleCheck(0)
    }

    private fun scheduleCheck(retries: Int) {
        val observed = pumps
        schedule(
            Runnable {
                if (!running || !hasWork()) {
                    armed.set(false)
                    // A dispatch between the empty check and disarming saw an
                    // armed timer and left the responsibility for waking to us.
                    if (running && hasWork()) arm()
                } else if (pumps != observed) {
                    // Steady animation may never empty the queue. Respect the
                    // existing frame-rate throttle while the pump makes progress.
                    scheduleCheck(0)
                } else {
                    wake()
                    val count = retries + 1
                    if ((count - WARN_AFTER) % WARN_INTERVAL == 0) warn(count)
                    scheduleCheck(count)
                }
            },
        )
    }

    private companion object {
        const val WARN_AFTER = 100
        const val WARN_INTERVAL = 600
    }
}
