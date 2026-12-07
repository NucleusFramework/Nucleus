package dev.nucleusframework.window.tao.dispatch

import androidx.compose.runtime.snapshots.Snapshot
import dev.nucleusframework.window.tao.TaoApplication
import dev.nucleusframework.window.tao.ffi.NativeTaoBridge
import kotlinx.coroutines.CoroutineDispatcher
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.coroutines.CoroutineContext

private const val FALLBACK_QUIESCE_TIMEOUT_SECONDS = 2L
private const val FALLBACK_THREAD_NAME = "Nucleus-Tao-Main-Fallback"

/**
 * Coroutine dispatcher that posts blocks onto the Tao main thread.
 *
 * Single-threaded model: blocks are queued in [pending] and drained by [pump]
 * on every `Event::MainEventsCleared` tick of the Tao event loop. Both
 * dispatch sites and pump call sites *must* run on the Tao main thread.
 *
 * Threading guarantee: [dispatch] is safe to call from any thread (the queue
 * is thread-safe), but [pump] must be invoked from the main thread only —
 * [TaoApplication] arranges that via the JNI event callback.
 */
internal object TaoMainDispatcher : CoroutineDispatcher() {
    private val logger = Logger.getLogger(TaoMainDispatcher::class.java.name)
    private val pending = ConcurrentLinkedQueue<Runnable>()

    /**
     * Thread reference for the Tao main thread. Captured eagerly from
     * [TaoApplication.run] before [NativeTaoBridge.nativeRunBlocking] takes the
     * thread over, so it is non-null as soon as user composition runs. When
     * `Dispatchers.Main` is used before any loop starts, the pre-loop fallback
     * thread captures itself here instead; [TaoApplication.run] later overwrites
     * it with the real main thread. On macOS, when that thread is not AppKit's
     * thread 0, the loop's first callback re-points it at the thread the loop
     * actually runs on (#829).
     *
     * Consumed by [TaoMainCoroutineDispatcher.isDispatchNeeded] and by
     * downstream `Dispatchers.Main` resolvers (most notably AndroidX
     * Lifecycle's `MainDispatcherChecker`) to recognise the Tao main thread as
     * the canonical UI thread.
     */
    @Volatile
    @JvmField
    internal var taoMainThread: Thread? = null

    /**
     * `true` once [TaoApplication.run] is about to hand the main thread to the
     * native Tao event loop (which drains [pending] via [pump] on every
     * `MAIN_EVENTS_CLEARED` tick). Until then the loop is not running, so a
     * fallback thread drains the queue instead — see [dispatch].
     *
     * Without this, adding `nucleus.window-runtime` to the classpath makes
     * [TaoMainDispatcherFactory] win the `Dispatchers.Main` ServiceLoader pick,
     * but any `Dispatchers.Main` use *before* (or entirely without) a running
     * loop would enqueue forever with nothing to drain it — e.g. a bare
     * `runBlocking(Dispatchers.Main) { … }` hangs indefinitely (issue #337).
     */
    @Volatile
    private var loopRunning = false

    /**
     * Coalesces fallback-drain submissions. Reset at the very start of the
     * drain task (before draining) so any dispatch racing the drain re-arms a
     * fresh task instead of being lost.
     */
    private val fallbackDrainPending = AtomicBoolean(false)

    /**
     * Single daemon thread that drains [pending] while the native Tao loop is
     * not running. It becomes the [taoMainThread] for the loop-less case so
     * that `Dispatchers.Main.immediate` re-entrancy (e.g. AndroidX Lifecycle's
     * `runBlocking(Dispatchers.Main.immediate)` probe) runs inline instead of
     * deadlocking on the single executor thread.
     *
     * Lazily created on first pre-loop dispatch and torn down again by
     * [onNativeLoopStarting] once the native loop takes over, so it is not left
     * parked for the whole app lifetime. Lifecycle transitions are guarded by
     * [fallbackLock].
     */
    private val fallbackLock = Any()
    private var fallbackExecutor: ExecutorService? = null

    /**
     * Thread that drains [pending] itself, through [drain], in place of the native loop and the
     * fallback thread; `null` (the default) leaves draining to those. Set by
     * [beginExternalDrain].
     */
    @Volatile
    private var externalDrainer: Thread? = null

    /** `true` while blocks wait in the queue. */
    internal val hasPending: Boolean get() = !pending.isEmpty()

    /**
     * Makes the calling thread the Tao main thread, which drains `Dispatchers.Main` itself with
     * [drain], for a host that renders scenes on its own thread with no Tao loop running: the
     * offscreen scene test harness. Without it, `Dispatchers.Main` blocks run on the fallback
     * thread, which also sends the global snapshot's apply notifications: concurrently with the
     * scene, it can apply a write made during layout after the scene already moved on to draw.
     * Compose's `postDelayed` dispatcher is `Dispatchers.Main` under the AWT-toolkit-free patch,
     * so every scene feeds it.
     *
     * Returns the function that ends it: it drains what is left on the calling thread, then
     * restores the previous main thread.
     */
    internal fun beginExternalDrain(): () -> Unit {
        val thread = Thread.currentThread()
        val previousMainThread = taoMainThread
        externalDrainer = thread
        taoMainThread = thread
        return {
            drainPending()
            externalDrainer = null
            taoMainThread = previousMainThread
            // Anything dispatched after the last drain goes back to the default drainer.
            if (hasPending) {
                if (loopRunning) wakeNativeForLeftovers() else scheduleFallbackDrain()
            }
        }
    }

    /**
     * Marks the native Tao loop as the active drainer. Called by
     * [TaoApplication.run] right before `nativeRunBlocking`, after the real main
     * thread has been captured into [taoMainThread].
     *
     * From this point [dispatch] wakes the native loop and the fallback drain is
     * retired. The fallback executor is shut down and **awaited** so no block
     * runs on the fallback thread once the native loop owns the main thread —
     * this both preserves main-thread affinity and, since it runs before
     * `LifecycleMainDispatcherPriming`, prevents a late fallback block from
     * re-poisoning AndroidX Lifecycle's `MainDispatcherChecker`. Any blocks the
     * fallback left behind are handed to [pump] via [wakeNativeForLeftovers].
     */
    internal fun onNativeLoopStarting() {
        loopRunning = true
        val executor = synchronized(fallbackLock) { fallbackExecutor.also { fallbackExecutor = null } }
        if (executor != null) {
            executor.shutdown()
            try {
                if (!executor.awaitTermination(FALLBACK_QUIESCE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    executor.shutdownNow()
                }
            } catch (_: InterruptedException) {
                executor.shutdownNow()
                Thread.currentThread().interrupt()
            }
        }
        wakeNativeForLeftovers()
    }

    /**
     * Wakes the native loop when it is the active drainer and [pending] still
     * holds blocks the fallback did not drain (or that arrived during the
     * hand-off). Without this the leftover blocks would sit undrained until an
     * unrelated OS event happened to fire `MAIN_EVENTS_CLEARED`.
     */
    private fun wakeNativeForLeftovers() {
        if (loopRunning &&
            !pending.isEmpty() &&
            NativeTaoBridge.isLoaded &&
            wakePending.compareAndSet(false, true)
        ) {
            NativeTaoBridge.nativeWake()
        }
    }

    /**
     * Coalesces native wake calls within a single pump cycle. Set on the
     * first dispatch after pump opened the gate, cleared in [pump] right
     * after the drain. While the gate is closed, subsequent dispatches just
     * enqueue — the in-flight wake will deliver them on the next pump.
     *
     * Without this gate, Compose's coroutine machinery (especially under
     * `infiniteRepeatable` animations and snapshot-apply observers) crosses
     * JNI on every resume and pegs the Tao loop at 100% CPU even when the
     * visible UI is idle.
     */
    private val wakePending = AtomicBoolean(false)

    /**
     * Re-arm throttle. When a pumped block re-dispatches itself synchronously
     * (very common with Compose's state-observer / snapshot-apply machinery —
     * `LazyColumn` + scrollbar can cycle through ~150 k pumps/sec at idle),
     * the pump→drain→re-arm→nativeWake→pump loop pegs the Tao main thread
     * at 100 % CPU. AWT-based backends don't see this because the EDT only
     * processes pending work at ~60 Hz; we mimic that here by deferring the
     * re-arm `nativeWake` through a small delay rather than calling it
     * synchronously inside [pump]. New external dispatches still wake the
     * loop immediately — the delay only applies when the queue is non-empty
     * *after* a drain (i.e. blocks added by the just-run blocks).
     */
    private const val PUMP_RE_ARM_INTERVAL_NS = 1_000_000_000L / 60

    /**
     * Multi-pass drain bounds. [pump] drains re-dispatched blocks in additional
     * passes within the *same* tick so a finite chain of coroutine continuations
     * (e.g. `StateFlow → flatMapLatest → cachedIn → Paging collectFrom`) resolves
     * in one pump instead of one hop per throttled (~16 ms) re-arm. Without this,
     * a ~9-hop Paging pager rebuild took ~150 ms on macOS during a scrollbar drag,
     * because each hop's continuation waited a full re-arm interval. The bounds cap
     * runaway self-redispatch (infiniteRepeatable / snapshot-apply churn): once a
     * pump exceeds [MAX_PUMP_PASSES] passes or the [PUMP_TIME_BUDGET_NS] wall-clock
     * budget, it stops and yields to rendering, falling back to the throttled re-arm.
     */
    private const val MAX_PUMP_PASSES = 64
    private const val PUMP_TIME_BUDGET_NS = 8_000_000L // 8 ms
    private var lastPumpNs = 0L
    private val pumpScheduler by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "TaoPumpScheduler").apply { isDaemon = true }
        }
    }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        pending.offer(block)
        if (externalDrainer != null) {
            // The external drainer runs it on its next drain.
            return
        }
        if (loopRunning) {
            // Wake the Tao event loop. Tao runs with `ControlFlow::Wait` and
            // would otherwise sleep until an OS event arrives, leaving this
            // block undrained whenever no window is currently driving the loop
            // (e.g. before the first frame, or after the last window closes).
            if (NativeTaoBridge.isLoaded && wakePending.compareAndSet(false, true)) {
                NativeTaoBridge.nativeWake()
            }
        } else {
            // The native loop is not running yet (or never will — e.g. a bare
            // `runBlocking(Dispatchers.Main) { … }` with no `nucleusApplication`).
            // Drive the queue on a dedicated fallback thread so Dispatchers.Main
            // works regardless. Handed off to `pump()` once the loop starts.
            scheduleFallbackDrain()
        }
    }

    private fun scheduleFallbackDrain() {
        if (!fallbackDrainPending.compareAndSet(false, true)) return
        // Resolve (creating on demand) the executor under the lock so we never
        // race onNativeLoopStarting's shutdown. If the loop has since taken
        // over, there is nothing to schedule — hand the block to pump() instead.
        val executor =
            synchronized(fallbackLock) {
                if (loopRunning) null else fallbackExecutor ?: newFallbackExecutor().also { fallbackExecutor = it }
            }
        if (executor == null) {
            fallbackDrainPending.set(false)
            wakeNativeForLeftovers()
            return
        }
        try {
            executor.execute {
                // Reset before draining so a dispatch racing this task re-arms
                // a fresh drain rather than being dropped.
                fallbackDrainPending.set(false)
                if (taoMainThread == null) {
                    taoMainThread = Thread.currentThread()
                }
                drainFallback()
            }
        } catch (_: RejectedExecutionException) {
            // onNativeLoopStarting shut the executor down between the lock and
            // here; the loop now owns draining.
            fallbackDrainPending.set(false)
            wakeNativeForLeftovers()
        }
    }

    private fun newFallbackExecutor(): ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, FALLBACK_THREAD_NAME).apply { isDaemon = true }
        }

    /**
     * Drains [pending] on the fallback thread until the queue empties or the
     * native loop takes over ([loopRunning]). If the loop took over mid-drain,
     * any blocks left behind are handed to the first [pump] via
     * [wakeNativeForLeftovers] rather than relying on an incidental
     * `MAIN_EVENTS_CLEARED` tick.
     */
    private fun drainFallback() {
        var ranAnything = false
        // An external drainer (beginExternalDrain) takes over like the native loop does.
        while (!loopRunning && externalDrainer == null) {
            val block = pending.poll() ?: break
            ranAnything = true
            @Suppress("TooGenericExceptionCaught")
            try {
                block.run()
            } catch (t: Throwable) {
                // Unlike pump(), stay log-only: the fallback drain runs while
                // the loop is NOT running (before it starts or after it
                // exited), so escalating a leftover block's failure to the
                // fatal path would race run()'s post-loop rethrow and could
                // turn a clean quit into exit 1 over teardown noise.
                logger.log(Level.SEVERE, "Unhandled exception in a block dispatched to the Tao main thread", t)
            }
        }
        if (ranAnything) {
            Snapshot.sendApplyNotifications()
        }
        wakeNativeForLeftovers()
    }

    /** Drains everything currently pending. New blocks dispatched while
     *  draining run on the next pump (no recursion). */
    fun pump() {
        drainPending()
        val pumpEndNs = System.nanoTime()
        // Open the gate so the next dispatch can re-arm. Order matters:
        // we open AFTER the drain so any re-dispatches done by the running
        // blocks above do not double-up the wake — they're already in
        // pending and will be picked up by either this pump cycle's
        // remaining iterations or the next one.
        wakePending.set(false)
        // Blocks added during drain need a fresh wake to schedule the next
        // pump. Throttle the re-arm: if we just pumped synchronously and
        // pending is non-empty due to a re-dispatch, defer the next wake
        // by `PUMP_RE_ARM_INTERVAL_NS` instead of waking immediately. External
        // dispatches arriving in the meantime go through the regular
        // [dispatch] path and wake the loop straight away.
        val sinceLast = pumpEndNs - lastPumpNs
        lastPumpNs = pumpEndNs
        if (!pending.isEmpty() &&
            NativeTaoBridge.isLoaded &&
            wakePending.compareAndSet(false, true)
        ) {
            if (sinceLast < PUMP_RE_ARM_INTERVAL_NS) {
                val delayNs = PUMP_RE_ARM_INTERVAL_NS - sinceLast
                pumpScheduler.schedule(
                    { if (NativeTaoBridge.isLoaded) NativeTaoBridge.nativeWake() },
                    delayNs,
                    TimeUnit.NANOSECONDS,
                )
            } else {
                NativeTaoBridge.nativeWake()
            }
        }
    }

    /**
     * Runs what is pending like [pump], without touching the wake gate: for a
     * caller outside the loop's own drain (a Windows session-end settle, #751)
     * that may call it many times in a row. [pump] reopens the gate and arms a
     * wake whenever work is left; called in a loop while an animation keeps the
     * queue busy, every call left one more wake behind, each of which re-armed
     * itself from then on — the loop then pumped many times per frame and
     * posted messages (a `WM_CLOSE`) waited behind them. Work left over here is
     * picked up by the wake already in flight, or armed by the next dispatch.
     */
    fun drain() {
        drainPending()
    }

    private fun drainPending() {
        // An external drainer has no loop to close: like the fallback thread, it only logs.
        val fatalOnThrow = externalDrainer !== Thread.currentThread()
        var ranAnything = false
        // Drain across multiple passes within this single pump so blocks that the
        // running blocks re-dispatch synchronously (the next hops of a coroutine
        // chain) run NOW instead of waiting for the next throttled re-arm. Each
        // pass snapshots the current queue size (no infinite loop on steady churn);
        // the pass count and a wall-clock budget bound a runaway redispatch and let
        // it yield to rendering + the throttled re-arm below.
        val deadlineNs = System.nanoTime() + PUMP_TIME_BUDGET_NS
        var pass = 0
        @Suppress("TooGenericExceptionCaught", "LoopWithTooManyJumpStatements")
        while (pass++ < MAX_PUMP_PASSES) {
            var remaining = pending.size
            if (remaining == 0) break
            var hitDeadline = false
            while (remaining-- > 0) {
                val block = pending.poll() ?: break
                ranAnything = true
                try {
                    block.run()
                } catch (t: Throwable) {
                    // Coroutine dispatches never throw here (DispatchedTask
                    // reports through the coroutine exception handler), so
                    // this catch fires only for raw Runnables — framework
                    // internals like the standalone-popup frame pump and the
                    // Windows/Linux a11y action dispatch. Those must take the
                    // #622 fatal path like every other dispatch: log-only
                    // would leave a popup frozen re-throwing every frame.
                    // reportFatal never throws and is first-report-wins, so
                    // the drain survives. Re-throwing would crash the Tao loop.
                    if (fatalOnThrow) {
                        TaoApplication.reportFatal(t)
                    } else {
                        logger.log(Level.SEVERE, "Unhandled exception in a block dispatched to the Tao main thread", t)
                    }
                }
                if (System.nanoTime() >= deadlineNs) {
                    hitDeadline = true
                    break
                }
            }
            if (hitDeadline) break
        }
        // Propagate snapshot writes performed by the blocks above. Compose's
        // `GlobalSnapshotManager` posts `Snapshot.sendApplyNotifications()`
        // to Skiko's `MainUIDispatcher` (= AWT EDT on JVM), but our event
        // loop runs on the Tao main thread independently from the EDT —
        // without this call, animation state writes performed in
        // `withFrameNanos` continuations land in the global snapshot but
        // their apply observers (notably `BaseComposeScene.
        // snapshotInvalidationTracker`) only fire whenever the EDT happens
        // to pump, freezing animations between input events.
        if (ranAnything) {
            Snapshot.sendApplyNotifications()
        }
    }
}
