package dev.nucleusframework.desktop.application.dsl

import java.io.Serializable

/**
 * A calendar interval for launchd's `StartCalendarInterval`.
 *
 * All fields are optional — omitted fields act as wildcards.
 * Weekday uses launchd convention: 0 = Sunday, 1 = Monday, ..., 6 = Saturday.
 */
public class CalendarInterval : Serializable {
    /** Month of the year (1–12). */
    public var month: Int? = null

    /** Day of the month (1–31). */
    public var day: Int? = null

    /** Day of the week (0 = Sunday, 1 = Monday, ..., 6 = Saturday). */
    public var weekday: Int? = null

    /** Hour of the day (0–23). */
    public var hour: Int? = null

    /** Minute of the hour (0–59). */
    public var minute: Int? = null

    /** Serialization constants. */
    public companion object {
        private const val serialVersionUID: Long = 1L
    }
}

/**
 * Build-system-agnostic launch agent specification consumed by `LaunchAgentPlistGenerator`.
 */
public data class LaunchAgentSpec(
    val label: String,
    val bundleProgram: String? = null,
    val programArguments: List<String> = emptyList(),
    val startInterval: Int? = null,
    val runAtLoad: Boolean = false,
    val keepAlive: Boolean = false,
    val calendarIntervals: List<CalendarInterval> = emptyList(),
    val processType: String = "Background",
) {
    /** The plist filename: `{label}.plist`. */
    public val plistFileName: String get() = "$label.plist"
}
