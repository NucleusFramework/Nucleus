package dev.nucleusframework.lab.probes.system.power

import dev.nucleusframework.systeminfo.SystemInfo
import dev.nucleusframework.systeminfo.model.PowerEvent
import dev.nucleusframework.systeminfo.model.PowerState
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.Flow

/** Port over `system-info`'s power API. */
interface PowerGateway {
    /** One read; `null` where the platform has no power monitor yet. Blocking. */
    fun read(): PowerState?

    fun states(): Flow<PowerState>

    fun events(): Flow<PowerEvent>

    /** Registers a handler run before the machine sleeps; closing it lets the OS go on without waiting. */
    fun beforeSuspend(handler: () -> Unit): AutoCloseable

    fun beforeShutdown(handler: () -> Unit): AutoCloseable
}

@ContributesBinding(AppScope::class)
@Inject
class NucleusPowerGateway : PowerGateway {
    override fun read(): PowerState? = SystemInfo.powerState()

    override fun states(): Flow<PowerState> = SystemInfo.powerStateFlow()

    override fun events(): Flow<PowerEvent> = SystemInfo.powerEventsFlow()

    override fun beforeSuspend(handler: () -> Unit): AutoCloseable = SystemInfo.onBeforeSuspend(handler)

    override fun beforeShutdown(handler: () -> Unit): AutoCloseable = SystemInfo.onBeforeShutdown(handler)
}
