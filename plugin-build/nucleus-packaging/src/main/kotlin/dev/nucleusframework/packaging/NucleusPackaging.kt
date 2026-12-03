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
@Suppress("TooManyFunctions")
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

    /**
     * Applies Nucleus build-time Compose Desktop bytecode transforms (Windows LCD/ClearType text
     * default and partial redraw layer damage hooks) to applicable [jars], writing patched copies
     * into [outputDir] and leaving untouched JARs in place.
     */
    public fun transformComposeBytecode(
        jars: List<File>,
        outputDir: File,
        enableLcdText: Boolean = true,
        enablePartialRedraw: Boolean = false,
        services: PackagingServices = PackagingServices(),
    ): List<File> =
        PrepareJarsStep.transformComposeBytecode(jars, outputDir, enableLcdText, enablePartialRedraw, services)

    /**
     * Strips foreign native libraries (`.so`, `.dll`, `.dylib`, `.jnilib`) built for operating
     * systems or CPU architectures other than [targetOs]/[targetArch] from [jars], writing cleaned
     * copies into [outputDir].
     */
    public fun cleanNativeLibs(
        jars: List<File>,
        outputDir: File,
        targetOs: TargetOs = TargetOs.current(),
        targetArch: TargetArch = TargetArch.current(),
        services: PackagingServices = PackagingServices(),
    ): List<File> = PrepareJarsStep.cleanNativeLibs(jars, outputDir, targetOs, targetArch, services)

    /**
     * Rewrites dependency JARs for store sandboxing (Mac App Store / Flatpak): replaces embedded
     * native libraries with deterministic markers, rewrites `System.load` / `Runtime.load` call
     * sites to route through the runtime sandbox shim, injects the shim JAR, and writes the
     * redirect manifest.
     */
    public fun prepareSandboxedJars(
        request: SandboxJarsRequest,
        services: PackagingServices = PackagingServices(),
    ): SandboxJarsResult = PrepareJarsStep.prepareSandboxedJars(request, services)

    /**
     * Runs ProGuard to shrink, optimize, and optionally obfuscate the application classpath,
     * including default Compose rules, allowlisted consumer rules, and JEP 493 `jimage` extraction
     * on JDK 25+ distributions without `jmods/`.
     */
    public fun runProguard(
        request: ProguardStepRequest,
        services: PackagingServices = PackagingServices(),
    ): ProguardStepResult = PrepareJarsStep.runProguard(request, services)

    /**
     * Flattens multiple input JARs (and optional loose files) into a single uber JAR, merging
     * `META-INF/services/` descriptors and optionally setting `Main-Class`.
     */
    public fun flattenJars(
        request: FlattenJarsRequest,
        services: PackagingServices = PackagingServices(),
    ): File = PrepareJarsStep.flattenJars(request, services)

    /**
     * Runs the complete Nucleus JAR preparation pipeline: `nucleus-app-metadata.jar` generation,
     * Compose bytecode transforms, foreign native library cleanup, optional store sandboxing,
     * optional ProGuard, and optional `singleJar` flattening.
     */
    public fun prepareJars(
        config: PackagingConfig,
        request: PrepareJarsRequest,
        services: PackagingServices = PackagingServices(),
    ): PrepareJarsResult = PrepareJarsStep.prepareJars(config, request, services)

    /**
     * Probes [javaHome] for its Java version, vendor, available JPMS modules, and presence of
     * `jlink`, `jpackage`, `jdeps`, and `keytool` without failing on missing packaging tools.
     */
    public fun probeRuntime(
        javaHome: File,
        services: PackagingServices = PackagingServices(),
    ): JdkRuntimeInfo = RuntimeImageStep.probeRuntime(javaHome, services)

    /**
     * Probes and validates a packaging JDK (minimum Java 17, required `jlink`/`jpackage` tools,
     * and macOS Homebrew vendor guard) and returns its [JdkRuntimeInfo].
     */
    public fun checkRuntime(
        request: CheckRuntimeRequest,
        services: PackagingServices = PackagingServices(),
    ): JdkRuntimeInfo = RuntimeImageStep.checkRuntime(request, services)

    /**
     * Runs `jdeps --print-module-deps` across the application classpath to suggest required JPMS
     * modules for `nativeDistributions.modules`.
     */
    public fun suggestRuntimeModules(
        request: SuggestModulesRequest,
        services: PackagingServices = PackagingServices(),
    ): List<String> = RuntimeImageStep.suggestModules(request, services)

    /**
     * Builds a minimized Java runtime image via `jlink` (optionally stripping JRE fonts and
     * importing configured `trustedCertificates` into `cacerts`) and returns the runtime directory.
     */
    public fun createRuntimeImage(
        config: PackagingConfig,
        request: RuntimeImageRequest,
        services: PackagingServices = PackagingServices(),
    ): File = RuntimeImageStep.createRuntimeImage(config, request, services)

    /**
     * Copies a JLink runtime image to [PatchCaCertificatesRequest.destRuntimeDir] (or patches it
     * in-place when source and destination match) and imports CA certificates into `cacerts`.
     */
    public fun patchCaCertificates(
        request: PatchCaCertificatesRequest,
        services: PackagingServices = PackagingServices(),
    ): File = RuntimeImageStep.patchCaCertificates(request, services)

    /**
     * Stages an application resources root directory into [targetDir], merging platform layers
     * (`common/`, `<os>/`, `<os>-<arch>/`) when present or copying the directory flat otherwise.
     */
    public fun stageAppResources(
        sourceDir: File,
        targetDir: File,
        targetOs: TargetOs = TargetOs.current(),
        targetArch: TargetArch = TargetArch.current(),
    ): File = AppImageStep.stageAppResources(sourceDir, targetDir, targetOs, targetArch)

    /**
     * Unpacks Nucleus JNI native libraries declared under `META-INF/nucleus/native-libraries/` out
     * of [jars] into [nativesDir] and strips `META-INF/nucleus/packaging-only/` entries into
     * [outJarsDir].
     */
    @Suppress("LongParameterList")
    public fun unpackNucleusNatives(
        jars: List<File>,
        mainJar: File,
        outJarsDir: File,
        nativesDir: File,
        targetOs: TargetOs = TargetOs.current(),
        targetArch: TargetArch = TargetArch.current(),
        services: PackagingServices = PackagingServices(),
    ): UnpackedNativesResult =
        AppImageStep.unpackNucleusNatives(jars, mainJar, outJarsDir, nativesDir, targetOs, targetArch, services)

    /**
     * Builds a self-contained `jpackage --type app-image` distribution (including Nucleus JNI and
     * Skiko native unpacking, platform resources, JVM flags, additional launchers, Windows MSVC
     * C-Runtime bundling, and macOS bundle post-processing).
     */
    public fun createAppImage(
        config: PackagingConfig,
        request: AppImageRequest,
        services: PackagingServices = PackagingServices(),
    ): AppImageResult = AppImageStep.createAppImage(config, request, services)

    /**
     * Trains a JDK 25+ Project Leyden AOT cache (`app.aot`) on a packaged app-image and injects it
     * into its launcher `.cfg`. Returns the generated `app.aot` file.
     */
    public fun generateAotCache(
        config: PackagingConfig,
        request: AotCacheRequest,
        services: PackagingServices = PackagingServices(),
    ): File = AotCacheStep.generate(config, request, services)

    /**
     * Packages an app-image into a distributable installer or archive for
     * [PackageInstallerRequest.targetFormat] via `electron-builder` (including Linux icon sets,
     * Polkit policies, Flathub `tar.gz` metadata, AppX assets, DEB XZ recompression, GPG signing,
     * and auto-update manifest generation).
     */
    public fun packageInstaller(
        config: PackagingConfig,
        request: PackageInstallerRequest,
        services: PackagingServices = PackagingServices(),
    ): PackageInstallerResult = InstallerStep.packageInstaller(config, request, services)

    /**
     * Submits a signed macOS package (`.dmg`, `.pkg`, or `.zip`) to Apple's notarization service
     * (`xcrun notarytool`), staples non-ZIP artifacts, and refreshes SHA-512/size checksums in
     * adjacent auto-update manifests.
     */
    public fun notarize(
        config: PackagingConfig,
        request: NotarizeRequest,
        services: PackagingServices = PackagingServices(),
    ): NotarizeResult = NotarizationStep.notarize(config, request, services)

    /**
     * Prepares the full GraalVM reachability metadata stack (L1 library metadata, L2 Oracle
     * metadata repository, L3 platform metadata, static ASM bytecode analysis, and project
     * resources) ready for `-H:ConfigurationFileDirectories=`.
     */
    public fun prepareGraalvmMetadata(
        config: PackagingConfig,
        request: GraalvmMetadataRequest,
        services: PackagingServices = PackagingServices(),
    ): GraalvmMetadataBundle = GraalvmMetadataStep.prepareMetadata(config, request, services)

    /**
     * Compiles a flattened uber JAR into a GraalVM native executable and stages the distributable
     * directory (binary, unpacked Nucleus JNI libraries, Skiko/GUI companion libraries, layered
     * application resources, and Linux `patchelf`/strip post-processing).
     */
    public fun buildGraalvmNativeImage(
        config: PackagingConfig,
        request: GraalvmNativeImageRequest,
        services: PackagingServices = PackagingServices(),
    ): GraalvmNativeImageResult = GraalvmNativeImageStep.build(config, request, services)

    /**
     * Runs the application under the GraalVM tracing agent (`native-image-agent`) to merge runtime
     * reachability metadata into [GraalvmAgentRequest.targetMetadataDir].
     */
    public fun runGraalvmTracingAgent(
        config: PackagingConfig,
        request: GraalvmAgentRequest,
        services: PackagingServices = PackagingServices(),
    ): Unit = GraalvmNativeImageStep.runAgent(config, request, services)

    /**
     * Executes the Oracle GraalVM Profile-Guided Optimization workflow: builds an instrumented
     * binary, runs it to capture `default.iprof`, and compiles the final PGO-optimized binary.
     */
    public fun runGraalvmPgo(
        config: PackagingConfig,
        request: GraalvmPgoRequest,
        services: PackagingServices = PackagingServices(),
    ): GraalvmNativeImageResult = GraalvmNativeImageStep.runPgo(config, request, services)

    /**
     * Merges per-format `<channel>*.yml` auto-update manifests into unified manifests and
     * optionally uploads them to S3 according to `config.nativeDistributions.publish.s3`.
     */
    public fun mergeUpdateYml(
        config: PackagingConfig,
        request: MergeUpdateYmlRequest,
        services: PackagingServices = PackagingServices(),
    ): MergeUpdateYmlResult = UpdateFeedStep.merge(config, request, services)

    /**
     * Serves merged auto-update manifests and companion installer artifacts over a local loopback
     * HTTP server supporting HTTP Range requests, throttling, and latency simulation.
     */
    public fun serveUpdateFeed(
        request: ServeUpdateFeedRequest,
        services: PackagingServices = PackagingServices(),
    ): Unit = UpdateFeedStep.serve(request, services)

    /**
     * Generates a Flathub submission repository (`<appId>.yml` and optional `flathub.json`) from a
     * local `tar.gz` archive or remote release URLs configured under `nativeDistributions.linux.flathub`.
     */
    public fun generateFlathubRepository(
        config: PackagingConfig,
        request: FlathubRepositoryRequest,
        services: PackagingServices = PackagingServices(),
    ): File = FlathubStep.generate(config, request, services)

    /**
     * High-level end-to-end JVM desktop packaging orchestrator composing runtime validation,
     * `jlink` runtime creation, JAR preparation, `jpackage` app-image creation, optional AOT cache
     * training, `electron-builder` installer packaging, multi-format update manifest merging, and
     * optional macOS notarization.
     */
    public fun packageAll(
        config: PackagingConfig,
        request: PackageAllRequest,
        services: PackagingServices = PackagingServices(),
    ): PackageAllResult = PackageAllStep.packageAll(config, request, services)
}
