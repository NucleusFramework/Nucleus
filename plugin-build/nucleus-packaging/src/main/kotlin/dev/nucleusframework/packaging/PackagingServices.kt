package dev.nucleusframework.packaging

/**
 * Host-provided services injected into Nucleus packaging steps.
 *
 * Adapters (Gradle plugin, CLI, Kotlin Toolchain plugin, etc.) supply their own [logger] and
 * [processExecutor] implementations so `nucleus-packaging` stays completely independent of any
 * build system or global console I/O.
 */
@ExperimentalNucleusPackagingApi
public data class PackagingServices(
    val logger: NucleusLogger = NoopNucleusLogger,
    val processExecutor: ProcessExecutor = ProcessBuilderExecutor,
)
