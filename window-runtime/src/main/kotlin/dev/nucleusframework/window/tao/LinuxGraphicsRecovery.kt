package dev.nucleusframework.window.tao

import dev.nucleusframework.window.tao.dispatch.DelayScheduler
import dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Graphics device loss on Linux (#1045): one recovery attempt at a time, on the
 * Tao event-loop thread, between render passes.
 *
 * Every Linux renderer (window scene, native popup layer, standalone panel)
 * owns a private robust EGL context, so unlike ANGLE on Windows there is no
 * shared display to terminate: a lost robust context can be destroyed and a
 * new one created straight away. A GPU reset loses every context at once,
 * though, and a context that has not drawn yet only notices on its next
 * frame, so the first loss rebuilds every registered renderer and reports the
 * outcome once.
 *
 * A rebuild can fail while the driver is still coming back (NVIDIA after a
 * suspend/resume, amdgpu mid-recovery): the renderers that failed stay stopped
 * and are retried every [RETRY_MILLIS] for up to [RETRY_TIMEOUT_SECONDS]. A
 * renderer that loses its fresh context during the attempt joins it. Past
 * [MAX_LOSSES] losses within [LOSS_WINDOW_MINUTES] the device is considered
 * gone for good and the loss is reported unrecovered.
 */
internal object LinuxGraphicsRecovery {
    private const val RETRY_MILLIS = 200L
    private const val RETRY_TIMEOUT_SECONDS = 10L
    private const val MAX_LOSSES = 5
    private const val LOSS_WINDOW_MINUTES = 5L

    private val logger = Logger.getLogger(LinuxGraphicsRecovery::class.java.name)
    private val hosts = linkedSetOf<GraphicsRecoveryHost>()

    /** Renderers released by the attempt in flight and not rebuilt yet, with their rebuild. */
    private val pendingRebuilds = LinkedHashMap<GraphicsRecoveryHost, () -> Unit>()
    private var attempt: Any? = null
    private val lossTimesNanos = ArrayDeque<Long>()

    /** Posts to the Tao event loop. Replaced by the unit tests, which have no loop. */
    internal var post: (() -> Unit) -> Unit = { block -> TaoMainDispatcher.dispatch(EmptyCoroutineContext) { block() } }

    /** Posts to the Tao event loop after a delay in ms. Replaced by the unit tests. */
    internal var postDelayed: (Long, () -> Unit) -> Unit = { millis, block ->
        DelayScheduler.schedule({ post(block) }, millis, TimeUnit.MILLISECONDS)
    }

    /** Monotonic clock, ns. Replaced by the unit tests. */
    internal var nanoTime: () -> Long = System::nanoTime

    /** Main thread. */
    fun register(host: GraphicsRecoveryHost) {
        hosts.add(host)
    }

    /** Main thread. A renderer that goes away mid-attempt is simply dropped from it. */
    fun unregister(host: GraphicsRecoveryHost) {
        hosts.remove(host)
        pendingRebuilds.remove(host)
    }

    /**
     * Reports that [host]'s context is lost ([status] is the native loss code,
     * for the log). Any thread: the render thread mid-frame or a swap thread.
     * Recovery always starts from a fresh event-loop task, outside the failing
     * render pass.
     */
    fun deviceLost(
        host: GraphicsRecoveryHost,
        status: Int,
    ) {
        post { onLoss(host, status) }
    }

    /** Test hook: the registered renderers, main thread. */
    internal val hostsForTest: List<GraphicsRecoveryHost> get() = hosts.toList()

    /** Discards an attempt queued by the event loop that is ending. */
    fun cancelPending() {
        attempt = null
        pendingRebuilds.clear()
        lossTimesNanos.clear()
    }

    /** Test hook: forgets every renderer and restores the real event loop and clock. */
    internal fun resetForTest() {
        cancelPending()
        hosts.clear()
        post = { block -> TaoMainDispatcher.dispatch(EmptyCoroutineContext) { block() } }
        postDelayed = { millis, block -> DelayScheduler.schedule({ post(block) }, millis, TimeUnit.MILLISECONDS) }
        nanoTime = System::nanoTime
    }

    private fun onLoss(
        host: GraphicsRecoveryHost,
        status: Int,
    ) {
        if (host !in hosts) return
        host.stopGraphics()
        if (TaoApplication.graphicsRecoveryFailed) return
        val current = attempt
        if (current != null) {
            // Lost again before the attempt finished: rebuild it once more.
            if (host !in pendingRebuilds) releaseInto(host)
            return
        }
        logger.warning("Graphics context lost (0x${Integer.toHexString(status)}); rebuilding every renderer")
        if (!noteLoss()) {
            logger.warning("Graphics device lost $MAX_LOSSES times within $LOSS_WINDOW_MINUTES min; giving up")
            hosts.forEach { it.stopGraphics() }
            complete(recovered = false)
            return
        }
        val next = Any()
        attempt = next
        post { if (attempt === next) recover(next) }
    }

    /** Records a loss; false once there were too many in the window. */
    private fun noteLoss(): Boolean {
        val now = nanoTime()
        val horizon = now - TimeUnit.MINUTES.toNanos(LOSS_WINDOW_MINUTES)
        while (lossTimesNanos.isNotEmpty() && lossTimesNanos.first() < horizon) lossTimesNanos.removeFirst()
        lossTimesNanos.addLast(now)
        return lossTimesNanos.size <= MAX_LOSSES
    }

    private fun recover(current: Any) {
        val participants = hosts.filter { it.canRecoverGraphics() }
        participants.forEach { it.stopGraphics() }
        participants.forEach { releaseInto(it) }
        val deadline = nanoTime() + TimeUnit.SECONDS.toNanos(RETRY_TIMEOUT_SECONDS)
        rebuild(current, deadline)
    }

    private fun releaseInto(host: GraphicsRecoveryHost) {
        val rebuild =
            runCatching { host.releaseGraphics() }
                .onFailure { logger.log(Level.WARNING, "Failed to release a lost renderer", it) }
                .getOrDefault {}
        pendingRebuilds[host] = rebuild
    }

    private fun rebuild(
        current: Any,
        deadlineNanos: Long,
    ) {
        if (attempt !== current) return
        val iterator = pendingRebuilds.entries.iterator()
        var lastFailure: Throwable? = null
        while (iterator.hasNext()) {
            val (host, rebuild) = iterator.next()
            if (host !in hosts) {
                iterator.remove()
                continue
            }
            val failure = runCatching(rebuild).exceptionOrNull()
            if (failure == null) {
                iterator.remove()
                host.resumeGraphics()
            } else {
                lastFailure = failure
            }
        }
        when {
            pendingRebuilds.isEmpty() -> complete(recovered = true)
            nanoTime() < deadlineNanos -> postDelayed(RETRY_MILLIS) { rebuild(current, deadlineNanos) }
            else -> {
                logger.log(Level.WARNING, "Failed to rebuild ${pendingRebuilds.size} lost renderer(s)", lastFailure)
                complete(recovered = false)
            }
        }
    }

    private fun complete(recovered: Boolean) {
        attempt = null
        pendingRebuilds.clear()
        TaoApplication.reportGraphicsDeviceLost(recovered)
    }
}
