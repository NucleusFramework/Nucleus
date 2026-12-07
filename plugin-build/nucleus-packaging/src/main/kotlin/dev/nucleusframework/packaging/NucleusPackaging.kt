package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.inferArtifactCoordinates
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
     * Extracts native libraries matching [targetOs]/[targetArch] from dependency [jars] flat into
     * [outputDir] for store sandboxing, and returns the extracted files.
     */
    public fun extractNativeLibs(
        jars: List<File>,
        outputDir: File,
        targetOs: TargetOs = TargetOs.current(),
        targetArch: TargetArch = TargetArch.current(),
        services: PackagingServices = PackagingServices(),
    ): List<File> = PrepareJarsStep.extractNativeLibs(jars, outputDir, targetOs, targetArch, services)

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
     * Creates a vtool-patched copy of the source JDK's `java` binary with `LC_BUILD_VERSION` set
     * to [PatchMacJvmRequest.sdkVersion], enabling macOS SDK-gated features such as Liquid Glass.
     */
    public fun patchMacJvm(
        request: PatchMacJvmRequest,
        services: PackagingServices = PackagingServices(),
    ): File = RuntimeImageStep.patchMacJvm(request, services)

    /**
     * Stages an application resources root directory into [targetDir], merging platform layers
     * (`common/`, `<os>/`, `<os>-<arch>/`) when present or copying the directory flat otherwise
     * (unless [layeredOnly] is `true`).
     */
    public fun stageAppResources(
        sourceDir: File,
        targetDir: File,
        targetOs: TargetOs = TargetOs.current(),
        targetArch: TargetArch = TargetArch.current(),
        layeredOnly: Boolean = false,
    ): File = AppImageStep.stageAppResources(sourceDir, targetDir, targetOs, targetArch, layeredOnly)

    /**
     * Unpacks Nucleus JNI native libraries declared under `META-INF/nucleus/native-libraries/` out
     * of [jars] into [nativesDir] and strips `META-INF/nucleus/packaging-only/` (plus any
     * [droppedEntries]) into [outJarsDir] or [singleOutputJar].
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
        droppedEntries: Set<String> = emptySet(),
        requireBundledMarker: Boolean = true,
        singleOutputJar: File? = null,
    ): UnpackedNativesResult =
        AppImageStep.unpackNucleusNatives(
            jars = jars,
            mainJar = mainJar,
            outJarsDir = outJarsDir,
            nativesDir = nativesDir,
            targetOs = targetOs,
            targetArch = targetArch,
            services = services,
            droppedEntries = droppedEntries,
            requireBundledMarker = requireBundledMarker,
            singleOutputJar = singleOutputJar,
        )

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
     * Resolves the rendered `electron-builder` configuration YAML, action-level settings fingerprint,
     * and referenced input files for [ResolveInstallerInputsRequest.targetFormat] without executing
     * `electron-builder`.
     */
    public fun resolveInstallerInputs(
        config: PackagingConfig,
        request: ResolveInstallerInputsRequest,
    ): ResolvedInstallerInputs = InstallerStep.resolveInputs(config, request)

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
     * Filters bundled L1 library `reachability-metadata.json` files from [jars] according to
     * [targetJavaVersion] and [headless] mode, writing accepted entries to [outputDir].
     */
    public fun filterGraalvmLibraryMetadata(
        jars: List<File>,
        targetJavaVersion: Int,
        headless: Boolean,
        outputDir: File,
        services: PackagingServices = PackagingServices(),
    ): GraalvmLibraryMetadataResult =
        GraalvmMetadataStep.filterLibraryMetadataStep(jars, targetJavaVersion, headless, outputDir, services)

    /**
     * Resolves L2 GraalVM reachability metadata directories from [zipFile] (or
     * `config.graalvm.metadataRepository.localZip`) matching Maven coordinates discovered in [jars].
     * When [outputDirsFile] is provided, writes the resolved directory paths one per line.
     */
    public fun resolveGraalvmMetadataRepository(
        config: PackagingConfig,
        jars: List<File>,
        zipFile: File? = null,
        outputDir: File,
        outputDirsFile: File? = null,
        services: PackagingServices = PackagingServices(),
    ): List<File> =
        GraalvmMetadataStep.resolveOracleRepoStep(config, jars, zipFile, outputDir, outputDirsFile, services)

    /**
     * Maven coordinates (`group:artifact:version`) of [jars] for L2 matching, to pass as
     * [GraalvmMetadataRequest.artifactCoordinates] when the JARs reaching the metadata step carry
     * none (a flattened JAR). Read from Gradle / Maven cache paths or embedded `pom.properties`;
     * failing that, from a `<artifact>-<version>.jar` file name whose artifact exists under exactly
     * one group of [metadataRepositoryZip]. A build tool that knows the real coordinates should pass
     * those instead.
     */
    public fun inferGraalvmArtifactCoordinates(
        jars: List<File>,
        metadataRepositoryZip: File?,
    ): List<String> = inferArtifactCoordinates(jars, metadataRepositoryZip)

    /**
     * Generates L3 platform reachability metadata for [targetOs] into [outputDir], including AWT/GUI
     * registrations when `headless` is disabled and optional [mainClass] entry-point reflection.
     */
    public fun generateGraalvmPlatformMetadata(
        config: PackagingConfig,
        outputDir: File,
        mainClass: String? = config.mainClass,
        targetOs: TargetOs = TargetOs.current(),
        services: PackagingServices = PackagingServices(),
    ): File = GraalvmMetadataStep.writePlatformMetadataStep(config, outputDir, mainClass, targetOs, services)

    /**
     * Runs static ASM bytecode analysis over classpath JARs and project class directories to produce
     * `reachability-metadata.json` for reflection, JNI, resources, and orphan/project classes.
     */
    public fun analyzeGraalvmStaticMetadata(
        request: GraalvmStaticMetadataRequest,
        services: PackagingServices = PackagingServices(),
    ): GraalvmStaticMetadataResult = GraalvmMetadataStep.analyzeStaticMetadataStep(request, services)

    /**
     * Scans [resourceDirs] for non-class project resources and writes `resource-config.json` into
     * [outputDir], returning the number of resource patterns emitted.
     */
    public fun generateGraalvmProjectResources(
        resourceDirs: List<File>,
        outputDir: File,
        services: PackagingServices = PackagingServices(),
    ): Int = GraalvmMetadataStep.generateProjectResourcesStep(resourceDirs, outputDir, services)

    /**
     * Cleans and audits a manual `reachability-metadata.json` directory by stripping entries already
     * covered by L1/L2/L3/static baselines or Kotlin agent noise, and optionally dropping
     * unresolvable types outside `exactReachabilityPackages`.
     */
    public fun cleanupGraalvmMetadata(
        request: GraalvmMetadataCleanupRequest,
        services: PackagingServices = PackagingServices(),
    ): GraalvmMetadataCleanupResult = GraalvmMetadataStep.cleanupMetadata(request, services)

    /**
     * Computes JVM arguments for launching the application under `-agentlib:native-image-agent` to
     * capture runtime reachability metadata into [agentOutputDir].
     */
    public fun graalvmAgentJvmArgs(
        config: PackagingConfig,
        appResourcesDir: File?,
        agentOutputDir: File,
        fallbackAppName: String,
        targetOs: TargetOs = TargetOs.current(),
    ): List<String> =
        GraalvmNativeImageStep.agentJvmArgs(config, appResourcesDir, agentOutputDir, fallbackAppName, targetOs)

    /**
     * Merges raw tracing-agent metadata from [GraalvmAgentMergeRequest.agentOutputDir] into
     * [GraalvmAgentMergeRequest.targetDir] and deduplicates entries covered by L1/L2/L3/static
     * baselines.
     */
    public fun mergeAndDeduplicateGraalvmAgentMetadata(
        request: GraalvmAgentMergeRequest,
        services: PackagingServices = PackagingServices(),
    ): Unit = GraalvmNativeImageStep.mergeAndDeduplicateAgentMetadata(request, services)

    /**
     * Compiles macOS Objective-C/C native-image linker stubs into [outputObjFile] using `clang`.
     */
    public fun compileGraalvmMacOsStubs(
        config: PackagingConfig,
        outputObjFile: File,
        workDir: File = outputObjFile.parentFile,
        projectDir: File? = null,
        services: PackagingServices = PackagingServices(),
    ): File = GraalvmNativeImageStep.compileMacOsStubs(config, outputObjFile, workDir, projectDir, services)

    /**
     * Generates a DPI-aware/UTF-8 Windows application manifest and `.rc` version/icon resource
     * script, compiling them into a `.res` object via `rc.exe`.
     */
    public fun compileGraalvmWindowsResources(
        request: GraalvmWindowsResourcesRequest,
        services: PackagingServices = PackagingServices(),
    ): File = GraalvmNativeImageStep.compileWindowsResources(request, services)

    /**
     * Builds the ordered `native-image` CLI arguments from [config] and [request] (including
     * `-march`, optimization/GC/memory, PGO, exact reachability, obfuscation SBOM, linker options,
     * and `-H:ConfigurationFileDirectories=`).
     */
    public fun buildGraalvmNativeImageArgs(
        config: PackagingConfig,
        request: GraalvmCompileArgsRequest,
        services: PackagingServices = PackagingServices(),
    ): List<String> = GraalvmNativeImageStep.buildNativeImageArgs(config, request, services)

    /**
     * Formats [args] for `native-image` invocation, writing `@argfile` on Windows to avoid
     * command-line length limits.
     */
    public fun formatGraalvmNativeImageCommandArgs(
        args: List<String>,
        argFile: File,
        targetOs: TargetOs = TargetOs.current(),
    ): List<String> = GraalvmNativeImageStep.formatCommandArgs(args, argFile, targetOs)

    /**
     * Resolves the effective package prefixes protected/tracked by exact reachability metadata for
     * [config] and [mainClass].
     */
    public fun resolveGraalvmExactReachabilityPackages(
        config: PackagingConfig,
        mainClass: String? = config.mainClass,
    ): List<String> = GraalvmNativeImageStep.exactReachabilityPackages(config, mainClass)

    /**
     * Computes exact reachability runtime flags (such as missing-registration reporting mode) to
     * pass when running a compiled GraalVM native executable.
     */
    public fun graalvmExactRuntimeArgs(
        config: PackagingConfig,
        mainClass: String? = config.mainClass,
        missingRegistrationMode: String? = null,
    ): List<String> = GraalvmNativeImageStep.exactRuntimeArgs(config, mainClass, missingRegistrationMode)

    /**
     * Stages a compiled GraalVM native binary into a runnable distributable directory
     * (`<macBundleName>.app` on macOS or `<packageName>/` on Windows/Linux), including JNI/Skiko/GUI
     * companion libraries, layered resources, Windows C runtime DLLs, Linux `patchelf`/strip, and
     * macOS signing/Info.plist/WidgetKit embedding.
     */
    public fun stageGraalvmDistributable(
        config: PackagingConfig,
        request: GraalvmStageDistributableRequest,
        services: PackagingServices = PackagingServices(),
    ): GraalvmStageDistributableResult = GraalvmNativeImageStep.stageDistributable(config, request, services)

    /**
     * Assembles a Mac App Store sandboxed GraalVM `.app` bundle from a regular `.app` bundle,
     * replacing the binary, signing third-party libraries into `Contents/Frameworks/`, writing
     * `nucleus-sandbox-manifest.properties`, patching Mach-O build versions, and re-signing.
     */
    public fun assembleSandboxedGraalvmMacApp(
        request: SandboxedGraalvmMacAppRequest,
        services: PackagingServices = PackagingServices(),
    ): File = GraalvmNativeImageStep.assembleSandboxedMacApp(request, services)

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
     * Assembles the macOS WidgetKit extension (`NucleusWidgets.appex`) and its sandbox
     * entitlements from `nativeDistributions.macOS.widgets` and the prebuilt extension carried by
     * `nucleus.widget-macos`.
     */
    public fun prepareMacWidgetsExtension(
        config: PackagingConfig,
        request: MacWidgetsRequest,
        services: PackagingServices = PackagingServices(),
    ): MacWidgetsResult = MacWidgetsStep.prepare(config, request, services)

    /**
     * Assembles a macOS `.app` bundle directory (`<bundleName>.app`) around a Kotlin/Native
     * executable, compiling optional layered icons via `actool`, writing `Info.plist`, and copying
     * Compose resources.
     */
    public fun createNativeMacAppDir(
        request: NativeMacAppDirRequest,
        services: PackagingServices = PackagingServices(),
    ): File = NativeMacAppStep.createAppDir(request, services)

    /**
     * Packages a macOS `.app` bundle created for Kotlin/Native into a `.dmg` disk image using
     * `hdiutil` and `osascript`, returning the generated `.dmg` file.
     */
    public fun packageNativeMacDmg(
        request: NativeMacDmgRequest,
        services: PackagingServices = PackagingServices(),
    ): File = NativeMacAppStep.packageDmg(request, services)

    /**
     * Resolves the canonical NFD-normalized macOS `.app` bundle directory name (without `.app`)
     * shared across `jpackage`, GraalVM native bundles, Kotlin/Native bundles, and
     * `electron-builder` installers.
     */
    public fun resolveMacBundleName(
        config: PackagingConfig,
        fallbackName: String,
    ): String =
        dev.nucleusframework.desktop.application.internal.resolveMacBundleName(
            bundleName = config.nativeDistributions.macOS.bundleName,
            appName = config.nativeDistributions.appName,
            packageName = config.nativeDistributions.macOS.packageName ?: config.nativeDistributions.packageName,
            fallback = fallbackName,
        )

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
