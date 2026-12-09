package dev.nucleusframework.lab.probes.system.power

import androidx.compose.runtime.Immutable
import dev.nucleusframework.lab.core.mvi.Delivery
import dev.nucleusframework.lab.core.mvi.Reducer
import dev.nucleusframework.lab.core.mvi.plusDelivery
import dev.nucleusframework.systeminfo.model.PowerEvent
import dev.nucleusframework.systeminfo.model.PowerState

/** What a before-suspend / before-shutdown handler is: which transition, and how long it works. */
enum class HandlerKind { Suspend, Shutdown }

@Immutable
data class PowerProbeState(
    val watching: Boolean = false,
    val state: PowerState? = null,
    /** The one-shot read, outside any watch. */
    val read: PowerState? = null,
    val suspendHandler: Boolean = false,
    val shutdownHandler: Boolean = false,
    /** How long each handler works, in ms: long enough to see the OS wait, short of its budget. */
    val workMillis: Int = DEFAULT_WORK_MILLIS,
    val deliveries: List<Delivery> = emptyList(),
) {
    companion object {
        const val DEFAULT_WORK_MILLIS = 2_000
    }
}

sealed interface PowerIntent {
    data object Read : PowerIntent

    data object ToggleWatch : PowerIntent

    data class ToggleHandler(
        val kind: HandlerKind,
    ) : PowerIntent

    data class SetWorkMillis(
        val millis: Int,
    ) : PowerIntent
}

sealed interface PowerProbeEvent {
    data class Read(
        val state: PowerState?,
    ) : PowerProbeEvent

    data class Watching(
        val watching: Boolean,
    ) : PowerProbeEvent

    data class StateChanged(
        val state: PowerState,
    ) : PowerProbeEvent

    data class HandlerArmed(
        val kind: HandlerKind,
        val armed: Boolean,
    ) : PowerProbeEvent

    data class WorkMillis(
        val millis: Int,
    ) : PowerProbeEvent

    /** An event, or a handler starting / ending, as the OS delivered it. */
    data class Delivered(
        val delivery: Delivery,
    ) : PowerProbeEvent
}

/** One line for the log: `Resumed after 1 h 02 min`, `Suspending`. */
fun PowerEvent.describe(): String =
    when (this) {
        PowerEvent.Suspending -> "Suspending"
        is PowerEvent.Resumed ->
            "Resumed" +
                (suspendedMillis?.let { " after ${durationText(it)}" } ?: ", duration unknown")
        PowerEvent.ShuttingDown -> "ShuttingDown"
        PowerEvent.ShutdownCancelled -> "ShutdownCancelled"
    }

/** `850 ms`, `42 s`, `3 min 05 s`, `2 h 07 min`. */
fun durationText(millis: Long): String {
    val seconds = millis / 1_000
    return when {
        millis < 1_000 -> "$millis ms"
        seconds < 60 -> "$seconds s"
        seconds < 3_600 -> "%d min %02d s".format(seconds / 60, seconds % 60)
        else -> "%d h %02d min".format(seconds / 3_600, seconds % 3_600 / 60)
    }
}

/** A tri-state flag as the probe shows it: `yes`, `no`, or `unknown here`. */
fun flag(value: Boolean?): String =
    when (value) {
        true -> "yes"
        false -> "no"
        null -> "unknown here"
    }

object PowerReducer : Reducer<PowerProbeState, PowerProbeEvent> {
    override fun reduce(
        state: PowerProbeState,
        event: PowerProbeEvent,
    ): PowerProbeState =
        when (event) {
            is PowerProbeEvent.Read -> state.copy(read = event.state)
            // A stopped watch shows no live state: what it showed would go stale unseen.
            is PowerProbeEvent.Watching ->
                state.copy(
                    watching = event.watching,
                    state = state.state.takeIf { event.watching },
                )
            is PowerProbeEvent.StateChanged -> state.copy(state = event.state)
            is PowerProbeEvent.HandlerArmed ->
                when (event.kind) {
                    HandlerKind.Suspend -> state.copy(suspendHandler = event.armed)
                    HandlerKind.Shutdown -> state.copy(shutdownHandler = event.armed)
                }
            is PowerProbeEvent.WorkMillis -> state.copy(workMillis = event.millis)
            is PowerProbeEvent.Delivered -> state.copy(deliveries = state.deliveries.plusDelivery(event.delivery))
        }
}
