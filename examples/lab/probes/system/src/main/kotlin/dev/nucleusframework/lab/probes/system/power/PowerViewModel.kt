package dev.nucleusframework.lab.probes.system.power

import androidx.lifecycle.ViewModel
import dev.nucleusframework.lab.core.commands.LabCommands
import dev.nucleusframework.lab.core.mvi.MviViewModel
import dev.nucleusframework.lab.core.mvi.unjudgedDelivery
import dev.nucleusframework.lab.core.timeline.Timeline
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.Job

@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@Inject
class PowerViewModel(
    private val gateway: PowerGateway,
    commands: LabCommands,
    timeline: Timeline,
) : MviViewModel<PowerProbeState, PowerIntent, PowerProbeEvent, Nothing>(
        PowerProbeState(),
        PowerReducer,
        timeline,
        PowerProbe.ID,
    ) {
    private var watch: Job? = null
    private val handlers = mutableMapOf<HandlerKind, AutoCloseable>()

    init {
        launch {
            onIntent(PowerIntent.Read)
            // nucleus-lab://probe/system.power?watch&suspend&shutdown
            onParams(commands) { params ->
                if (params.flag("watch") && watch == null) onIntent(PowerIntent.ToggleWatch)
                HandlerKind.entries.forEach { kind ->
                    if (params.flag(kind.name.lowercase()) &&
                        kind !in handlers
                    ) {
                        onIntent(PowerIntent.ToggleHandler(kind))
                    }
                }
            }
        }
    }

    override suspend fun handle(intent: PowerIntent) {
        when (intent) {
            PowerIntent.Read -> dispatch(PowerProbeEvent.Read(io { gateway.read() }))
            PowerIntent.ToggleWatch -> toggleWatch()
            is PowerIntent.ToggleHandler -> toggleHandler(intent.kind)
            is PowerIntent.SetWorkMillis ->
                reduceSilently(
                    PowerProbeEvent.WorkMillis(intent.millis.coerceIn(0, MAX_WORK_MILLIS)),
                )
        }
    }

    private fun toggleWatch() {
        watch?.let {
            it.cancel()
            watch = null
            dispatch(PowerProbeEvent.Watching(false))
            return
        }
        dispatch(PowerProbeEvent.Watching(true))
        watch =
            launch {
                val events =
                    launch {
                        gateway.events().collect {
                            dispatch(
                                PowerProbeEvent.Delivered(unjudgedDelivery(it.describe())),
                            )
                        }
                    }
                try {
                    gateway.states().collect { dispatch(PowerProbeEvent.StateChanged(it)) }
                } finally {
                    events.cancel()
                }
            }
    }

    // A handler that works [workMillis]: the OS waits for it within its budget, and the log shows
    // when it began and ended against Suspending / Resumed.
    private fun toggleHandler(kind: HandlerKind) {
        handlers.remove(kind)?.let {
            it.close()
            dispatch(PowerProbeEvent.HandlerArmed(kind, false))
            return
        }
        val work = state.value.workMillis.toLong()
        val name = kind.name.lowercase()
        val handler = {
            dispatch(PowerProbeEvent.Delivered(unjudgedDelivery("before-$name handler: working $work ms")))
            Thread.sleep(work)
            dispatch(PowerProbeEvent.Delivered(unjudgedDelivery("before-$name handler: done")))
        }
        handlers[kind] =
            when (kind) {
                HandlerKind.Suspend -> gateway.beforeSuspend(handler)
                HandlerKind.Shutdown -> gateway.beforeShutdown(handler)
            }
        dispatch(PowerProbeEvent.HandlerArmed(kind, true))
    }

    override fun onCleared() {
        handlers.values.forEach(AutoCloseable::close)
        handlers.clear()
        super.onCleared()
    }

    private companion object {
        const val MAX_WORK_MILLIS = 60_000
    }
}
