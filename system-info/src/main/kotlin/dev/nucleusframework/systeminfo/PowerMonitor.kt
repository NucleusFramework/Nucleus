package dev.nucleusframework.systeminfo

import dev.nucleusframework.systeminfo.model.PowerCapability
import dev.nucleusframework.systeminfo.model.PowerEvent
import dev.nucleusframework.systeminfo.model.PowerSource
import dev.nucleusframework.systeminfo.model.PowerState
import dev.nucleusframework.systeminfo.model.ThermalState
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/**
 * The native side of a [PowerMonitor]: one monitor thread per generation.
 *
 * [start] and [stop] never wait for the monitor thread (a handler running on a callback of that
 * thread may be what stops it): a stopped generation may still call back for a while, and its
 * callbacks are dropped by generation. All three calls are serialized by the [PowerMonitor].
 */
internal interface PowerNative {
    /** Starts generation [generation]; `false` when nothing can be watched. */
    fun start(generation: Long): Boolean

    /** Asks the running generation to end. Never blocks. */
    fun stop()

    /** Holds (or drops) the OS's delay locks that make it wait for the handlers. Never blocks. */
    fun setInhibitors(
        suspend: Boolean,
        shutdown: Boolean,
    )
}

/**
 * Reference-counted owner of the native power monitor, shared by every collector of the state and
 * event flows and every registered handler: the first one starts it, the last one stops it.
 *
 * The handler lists decide whether the native side holds the OS's delay locks, so a session
 * without handlers never makes the machine wait for this process.
 */
internal class PowerMonitor(
    private val native: PowerNative,
    private val fallback: () -> PowerState?,
) {
    private class Snapshot(
        val generation: Long,
        val state: PowerState,
    )

    private class Registration(
        val handler: () -> Unit,
    )

    private val lock = Any()
    private var users = 0
    private var nextGeneration = 0L

    // The generation whose callbacks count, 0 when none: callbacks never take [lock].
    @Volatile private var generation = 0L

    private val state = MutableStateFlow<Snapshot?>(null)
    private val events =
        MutableSharedFlow<PowerEvent>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val suspendHandlers = CopyOnWriteArrayList<Registration>()
    private val shutdownHandlers = CopyOnWriteArrayList<Registration>()
    private val worker =
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, HANDLER_THREAD).apply { isDaemon = true }
        }

    /** The last state of the running monitor, `null` when it is not running. */
    fun current(): PowerState? = state.value?.state

    fun stateChanges(): Flow<PowerState> =
        flow {
            acquire()
            try {
                emitAll(state.mapNotNull { it?.state }.distinctUntilChanged())
            } finally {
                release()
            }
        }

    fun eventChanges(): Flow<PowerEvent> =
        flow {
            // Acquired once subscribed, so the first event of the new monitor cannot be missed.
            val acquired = AtomicBoolean(false)
            try {
                emitAll(
                    events.onSubscription {
                        acquire()
                        acquired.set(true)
                    },
                )
            } finally {
                if (acquired.get()) release()
            }
        }

    fun onBeforeSuspend(handler: () -> Unit): AutoCloseable = register(suspendHandlers, handler)

    fun onBeforeShutdown(handler: () -> Unit): AutoCloseable = register(shutdownHandlers, handler)

    // --- Native callbacks: any thread, never under [lock] ----------------------------------------

    fun onState(
        generation: Long,
        newState: PowerState,
    ) {
        // A stale generation must not overwrite the state of the next one: re-checked on every retry.
        state.update { current -> if (isCurrent(generation)) Snapshot(generation, newState) else current }
    }

    fun onEvent(
        generation: Long,
        event: PowerEvent,
    ) {
        if (isCurrent(generation)) events.tryEmit(event)
    }

    /**
     * The machine is about to sleep: emits [PowerEvent.Suspending], then runs the suspend handlers
     * and returns once they are done or [budgetMs] has passed. The native side releases its delay
     * lock when this returns. With no budget (no lock held) the handlers still run, unwaited.
     */
    fun onSuspending(
        generation: Long,
        budgetMs: Long,
    ) {
        if (!isCurrent(generation)) return
        events.tryEmit(PowerEvent.Suspending)
        runHandlers("suspend", suspendHandlers, budgetMs)
    }

    /** The session is ending: the counterpart of [onSuspending] for [PowerEvent.ShuttingDown]. */
    fun onShuttingDown(
        generation: Long,
        budgetMs: Long,
    ) {
        if (!isCurrent(generation)) return
        events.tryEmit(PowerEvent.ShuttingDown)
        runHandlers("shutdown", shutdownHandlers, budgetMs)
    }

    // 0 is "stopped", never a generation the native side was given.
    private fun isCurrent(generation: Long): Boolean = generation != 0L && generation == this.generation

    // --- Lifecycle ----------------------------------------------------------------------------

    private fun register(
        list: MutableList<Registration>,
        handler: () -> Unit,
    ): AutoCloseable {
        val registration = Registration(handler)
        synchronized(lock) {
            list += registration
            acquireLocked()
            syncInhibitorsLocked()
        }
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                synchronized(lock) {
                    list -= registration
                    syncInhibitorsLocked()
                    releaseLocked()
                }
            }
        }
    }

    private fun acquire() = synchronized(lock) { acquireLocked() }

    private fun release() = synchronized(lock) { releaseLocked() }

    private fun acquireLocked() {
        if (users++ > 0) return
        val started = ++nextGeneration
        generation = started
        if (native.start(started)) {
            syncInhibitorsLocked()
        } else {
            generation = 0
            state.value = fallback()?.let { Snapshot(0, it) }
        }
    }

    private fun releaseLocked() {
        check(users > 0) { "PowerMonitor released more often than acquired" }
        if (--users > 0) return
        val running = generation != 0L
        // Generation first: a callback retrying its update then sees it is stale.
        generation = 0
        state.value = null
        if (running) native.stop()
    }

    private fun syncInhibitorsLocked() {
        if (generation == 0L) return
        native.setInhibitors(suspendHandlers.isNotEmpty(), shutdownHandlers.isNotEmpty())
    }

    private fun runHandlers(
        what: String,
        handlers: List<Registration>,
        budgetMs: Long,
    ) {
        val pending = handlers.toList()
        if (pending.isEmpty()) return
        // One task per handler: a slow one does not eat the others' budget.
        val futures: List<Future<*>> = pending.map { registration -> worker.submit { registration.handler() } }
        if (budgetMs <= 0) return
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        for (future in futures) {
            val left = deadline - System.nanoTime()
            try {
                future.get(left.coerceAtLeast(0), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                logger.warning("A before-$what handler took over $budgetMs ms; the system goes on without it")
            } catch (e: ExecutionException) {
                logger.log(Level.WARNING, "A before-$what handler failed", e.cause)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    internal companion object {
        const val HANDLER_THREAD = "nucleus-power-handler"
        private const val EVENT_BUFFER = 64
        private val logger: Logger = Logger.getLogger(PowerMonitor::class.java.name)
    }
}

// Codes mirrored in the native nucleus_system_info_power.c of each platform.
internal const val POWER_SLOT_SOURCE = 0
internal const val POWER_SLOT_BATTERY_LOW = 1
internal const val POWER_SLOT_LOW_POWER = 2
internal const val POWER_SLOT_LOCKED = 3
internal const val POWER_SLOT_DISPLAY_ON = 4
internal const val POWER_SLOT_THERMAL = 5
internal const val POWER_SLOT_CAPABILITIES = 6
internal const val POWER_SLOT_COUNT = 7

internal const val POWER_EVENT_RESUMED = 2
internal const val POWER_EVENT_SHUTDOWN_CANCELLED = 4

/** Decodes the native state array: tri-state slots are `-1` unknown, `0` false, `1` true. */
internal fun powerStateOf(values: IntArray): PowerState? {
    if (values.size < POWER_SLOT_COUNT) return null

    fun flag(slot: Int): Boolean? =
        when (values[slot]) {
            0 -> false
            1 -> true
            else -> null
        }
    val mask = values[POWER_SLOT_CAPABILITIES]
    return PowerState(
        powerSource = PowerSource.entries.getOrElse(values[POWER_SLOT_SOURCE]) { PowerSource.UNKNOWN },
        isBatteryLow = flag(POWER_SLOT_BATTERY_LOW),
        isLowPowerMode = flag(POWER_SLOT_LOW_POWER),
        isScreenLocked = flag(POWER_SLOT_LOCKED),
        isDisplayOn = flag(POWER_SLOT_DISPLAY_ON),
        thermalState = ThermalState.entries.getOrNull(values[POWER_SLOT_THERMAL]),
        capabilities = PowerCapability.entries.filterTo(mutableSetOf()) { mask and (1 shl it.ordinal) != 0 },
    )
}

/** Decodes a native event; `null` for the ones that run handlers (they have their own callbacks). */
internal fun powerEventOf(
    kind: Int,
    value: Long,
): PowerEvent? =
    when (kind) {
        POWER_EVENT_RESUMED -> PowerEvent.Resumed(value.takeIf { it >= 0 })
        POWER_EVENT_SHUTDOWN_CANCELLED -> PowerEvent.ShutdownCancelled
        else -> null
    }
