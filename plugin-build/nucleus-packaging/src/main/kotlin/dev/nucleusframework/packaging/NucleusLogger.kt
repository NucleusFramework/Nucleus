package dev.nucleusframework.packaging

/**
 * Minimal build-system-agnostic logging abstraction injected by packaging adapters (Gradle plugin,
 * CLI, Kotlin Toolchain plugin, or custom integrations).
 */
@ExperimentalNucleusPackagingApi
public interface NucleusLogger {
    /** Emits a verbose diagnostic message. */
    public fun debug(message: String)

    /** Emits an informational message. */
    public fun info(message: String)

    /** Emits a user-facing progress message. */
    public fun lifecycle(message: String)

    /** Emits a warning message. */
    public fun warn(message: String)

    /** Emits an error message. */
    public fun error(message: String)
}

/** No-op [NucleusLogger] for tests and silent invocations. */
@ExperimentalNucleusPackagingApi
public object NoopNucleusLogger : NucleusLogger {
    override fun debug(message: String): Unit = Unit

    override fun info(message: String): Unit = Unit

    override fun lifecycle(message: String): Unit = Unit

    override fun warn(message: String): Unit = Unit

    override fun error(message: String): Unit = Unit
}
