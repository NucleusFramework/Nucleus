package dev.nucleusframework.core

/**
 * Minimal build-system-agnostic logging abstraction shared between the Gradle plugin and the CLI.
 */
interface NucleusLogger {
    /** Emits a verbose diagnostic message. */
    fun debug(message: String)

    /** Emits an informational message. */
    fun info(message: String)

    /** Emits a user-facing progress message. */
    fun lifecycle(message: String)

    /** Emits a warning message. */
    fun warn(message: String)

    /** Emits an error message. */
    fun error(message: String)
}

/** No-op [NucleusLogger] for tests and silent invocations. */
object NoopNucleusLogger : NucleusLogger {
    override fun debug(message: String) = Unit

    override fun info(message: String) = Unit

    override fun lifecycle(message: String) = Unit

    override fun warn(message: String) = Unit

    override fun error(message: String) = Unit
}
