package dev.nucleusframework.packaging

import java.io.File

/**
 * Public entry point for Nucleus desktop packaging steps.
 *
 * Each function represents a self-contained, build-system-agnostic packaging stage that accepts
 * explicit inputs, writes into an explicit output directory, and returns a typed result without
 * reading hidden environment or process state.
 */
@ExperimentalNucleusPackagingApi
public object NucleusPackaging {
    /**
     * Resolves all `nucleus/nucleus-app.properties` metadata and runtime optimization entries from
     * [config] and [request] without writing to disk.
     *
     * Useful for build systems (such as Gradle) that snapshot resolved scalar inputs for
     * incremental up-to-date checks before calling [writeAppProperties] during task execution.
     */
    public fun resolveAppProperties(
        config: PackagingConfig,
        request: AppPropertiesRequest,
    ): ResolvedAppProperties = AppPropertiesStep.resolve(config, request)

    /**
     * Writes already-resolved [properties] into [outputDir] as `nucleus/nucleus-app.properties`,
     * and optionally bundles them into `nucleus-app-metadata.jar` when [createMetadataJar] is
     * `true`.
     */
    public fun writeAppProperties(
        properties: ResolvedAppProperties,
        outputDir: File,
        createMetadataJar: Boolean = false,
        services: PackagingServices = PackagingServices(),
    ): AppPropertiesResult = AppPropertiesStep.write(properties, outputDir, createMetadataJar, services)

    /**
     * Resolves and generates `nucleus/nucleus-app.properties` into [outputDir] (and optionally
     * `nucleus-app-metadata.jar` when [AppPropertiesRequest.createMetadataJar] is `true`).
     */
    public fun generateAppProperties(
        config: PackagingConfig,
        request: AppPropertiesRequest,
        outputDir: File,
        services: PackagingServices = PackagingServices(),
    ): AppPropertiesResult =
        writeAppProperties(
            properties = resolveAppProperties(config, request),
            outputDir = outputDir,
            createMetadataJar = request.createMetadataJar,
            services = services,
        )

    /**
     * Computes the effective JVM arguments (selected GC, optimization heap/runtime flags, and
     * user-supplied [PackagingConfig.jvmArgs]) without duplicating or clobbering explicit user
     * flags.
     */
    public fun effectiveJvmArgs(config: PackagingConfig): List<String> = RunJvmArgsStep.effectiveJvmArgs(config)

    /**
     * Computes the complete list of JVM arguments and system properties to inject into a
     * build-tool development `run` task (default desktop opens/native-access flags, GC,
     * `nucleus.executable.type=dev`, `nucleus.app.id`, macOS Dock name/icon, optimization flags,
     * user `jvmArgs`, debug switches, `compose.application.resources.dir`, and optional `-splash`).
     */
    public fun runJvmArgs(
        config: PackagingConfig,
        request: RunJvmArgsRequest,
        services: PackagingServices = PackagingServices(),
    ): List<String> = RunJvmArgsStep.computeRunJvmArgs(config, request, services)
}
