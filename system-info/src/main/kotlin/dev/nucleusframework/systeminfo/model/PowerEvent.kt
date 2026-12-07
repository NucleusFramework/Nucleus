package dev.nucleusframework.systeminfo.model

/** A power transition: what [dev.nucleusframework.systeminfo.SystemInfo.powerEventsFlow] emits. */
public sealed interface PowerEvent {
    /**
     * The machine is about to sleep. A collector may run after it already slept: work that must finish
     * first belongs in [dev.nucleusframework.systeminfo.SystemInfo.onBeforeSuspend].
     */
    public data object Suspending : PowerEvent

    /**
     * The machine woke up. Emitted even when [Suspending] was missed.
     *
     * @property suspendedMillis how long the machine slept, `null` when unknown
     */
    public data class Resumed(
        val suspendedMillis: Long?,
    ) : PowerEvent

    /** The session is ending: logout, shutdown or reboot. */
    public data object ShuttingDown : PowerEvent

    /** The end announced by [ShuttingDown] was called off. */
    public data object ShutdownCancelled : PowerEvent
}
