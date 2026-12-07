package dev.nucleusframework.systeminfo.model

/**
 * The machine's power and session state, as [dev.nucleusframework.systeminfo.SystemInfo.powerState] and
 * [dev.nucleusframework.systeminfo.SystemInfo.powerStateFlow] report it.
 *
 * A `null` field is one this OS or session cannot tell (see [capabilities]): never read it as `false`.
 */
public data class PowerState(
    /** Where the machine draws its power from. A desktop without a battery reads [PowerSource.AC]. */
    val powerSource: PowerSource,
    /**
     * The OS's own low-battery warning is up (Linux: UPower's `WarningLevel` low or worse; Windows: on
     * battery at or below the power plan's low battery level). `false` without a battery.
     */
    val isBatteryLow: Boolean?,
    /**
     * A power-saving mode is on (Linux: the `power-saver` profile; macOS: Low Power Mode; Windows: battery
     * saver or Energy Saver).
     */
    val isLowPowerMode: Boolean?,
    /**
     * The session's screen is locked (Linux: logind's `LockedHint`, or the screensaver inside a Flatpak;
     * Windows: the session's lock state; macOS: the screen lock notifications).
     */
    val isScreenLocked: Boolean?,
    /**
     * The display is on (Windows: the console display, dimmed counting as on; macOS: needs a running
     * `NSApp`). Not reported on Linux.
     */
    val isDisplayOn: Boolean?,
    /**
     * How hot the machine runs, as the OS rates it (macOS: `NSProcessInfo.thermalState`). Not reported on
     * Linux and Windows.
     */
    val thermalState: ThermalState?,
    /** What this OS and session can report: anything else stays `null` and never arrives as an event. */
    val capabilities: Set<PowerCapability>,
)

/** Where the machine draws its power from. */
public enum class PowerSource {
    /** Not known (no power service reachable). */
    UNKNOWN,

    /** Mains power, or a machine without a battery. */
    AC,

    /** The battery. */
    BATTERY,
}

/** The OS's rating of the machine's thermal pressure. */
public enum class ThermalState {
    /** No pressure. */
    NOMINAL,

    /** Slightly elevated: fans may be audible. */
    FAIR,

    /** High: the OS throttles; reduce background work. */
    SERIOUS,

    /** Critical: the OS throttles hard; stop non-essential work. */
    CRITICAL,
}

/** One thing the power monitor can report on this OS and session. */
public enum class PowerCapability {
    /** [PowerEvent.Suspending] and [PowerEvent.Resumed] arrive. */
    SUSPEND_EVENTS,

    /**
     * Handlers registered with [dev.nucleusframework.systeminfo.SystemInfo.onBeforeSuspend] run before the
     * machine sleeps, which waits for them within its budget.
     */
    SUSPEND_HANDLERS,

    /** [PowerEvent.ShuttingDown] and [PowerEvent.ShutdownCancelled] arrive. */
    SHUTDOWN_EVENTS,

    /**
     * Handlers registered with [dev.nucleusframework.systeminfo.SystemInfo.onBeforeShutdown] run before the
     * session ends, which waits for them within its budget.
     */
    SHUTDOWN_HANDLERS,

    /** [PowerState.powerSource] is known. */
    POWER_SOURCE,

    /** [PowerState.isBatteryLow] is known. */
    BATTERY_LOW,

    /** [PowerState.isLowPowerMode] is known. */
    LOW_POWER_MODE,

    /** [PowerState.isScreenLocked] is known. */
    SCREEN_LOCK,

    /** [PowerState.isDisplayOn] is known. */
    DISPLAY_STATE,

    /** [PowerState.thermalState] is known. */
    THERMAL_STATE,
}
