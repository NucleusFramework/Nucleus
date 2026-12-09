@file:Suppress("TooManyFunctions")

package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.ExactReachabilityMetadata
import dev.nucleusframework.desktop.application.dsl.NativeImageMarch
import dev.nucleusframework.desktop.application.internal.APP_EXECUTABLE_TYPE
import dev.nucleusframework.desktop.application.internal.APP_RESOURCES_DIR
import dev.nucleusframework.desktop.application.internal.CoreArgFile
import dev.nucleusframework.desktop.application.internal.CoreGraalvmMacPackaging
import dev.nucleusframework.desktop.application.internal.CoreGraalvmPackaging
import dev.nucleusframework.desktop.application.internal.GraalvmMetadataCleanup
import dev.nucleusframework.desktop.application.internal.MissingRegistrationReportingMode
import dev.nucleusframework.desktop.application.internal.analyzer.BytecodeAnalyzer
import dev.nucleusframework.desktop.application.internal.analyzer.ReflectionEntry
import dev.nucleusframework.desktop.application.internal.analyzer.buildReachabilityMetadataJson
import dev.nucleusframework.desktop.application.internal.deduplicateAgainstLibraryMetadata
import dev.nucleusframework.desktop.application.internal.discoverMavenArtifactCoordinates
import dev.nucleusframework.desktop.application.internal.parseArtifactCoordinateStrings
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.files.shipsSkikoBesideExecutable
import dev.nucleusframework.desktop.application.internal.files.skikoEntriesDroppedFromImage
import dev.nucleusframework.desktop.application.internal.filterLibraryMetadata
import dev.nucleusframework.desktop.application.internal.generateProjectResourceMetadata
import dev.nucleusframework.desktop.application.internal.graalvmVersionOf
import dev.nucleusframework.desktop.application.internal.isOracleGraalvmInstallation
import dev.nucleusframework.desktop.application.internal.mergeJsonArrayConfig
import dev.nucleusframework.desktop.application.internal.mergeReachabilityMetadata
import dev.nucleusframework.desktop.application.internal.nativeImageGcArgs
import dev.nucleusframework.desktop.application.internal.resolveExactReachabilityMetadata
import dev.nucleusframework.desktop.application.internal.resolveMetadataRepositoryFromArtifacts
import dev.nucleusframework.desktop.application.internal.resolveMlProfileInferenceArgs
import dev.nucleusframework.desktop.application.internal.resolveNativeImageGc
import dev.nucleusframework.desktop.application.internal.withoutSemVerSuffix
import dev.nucleusframework.desktop.application.internal.writePlatformMetadata
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

private const val DEFAULT_TARGET_JAVA_VERSION = 25
private const val MAX_LOGGED_PROJECT_CLASSES = 50
private val AGENT_INDIVIDUAL_CONFIG_FILES =
    listOf(
        "reflect-config.json",
        "jni-config.json",
        "resource-config.json",
        "proxy-config.json",
        "serialization-config.json",
    )

/** Resolved GraalVM installation metadata required for `native-image` builds and tracing agent runs. */
@ExperimentalNucleusPackagingApi
public data class GraalvmToolchainInfo(
    /** GraalVM JDK home directory. */
    val home: File,
    /** Path to the `native-image` executable (`native-image` or `native-image.cmd`). */
    val nativeImage: File,
    /** `true` when this installation is Oracle GraalVM (enabling `-O3`, G1 GC, PGO, etc.). */
    val isOracle: Boolean,
    /** Optional GraalVM release version string (e.g. `25.0.1`). */
    val version: String? = null,
)

/** Summary counts returned by [NucleusPackaging.filterGraalvmLibraryMetadata]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmLibraryMetadataResult(
    /** Number of conditional/unconditional library metadata files included. */
    val includedCount: Int,
    /** Number of library metadata files skipped by package matching or headless mode. */
    val skippedCount: Int,
)

/** Inputs for [NucleusPackaging.analyzeGraalvmStaticMetadata]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmStaticMetadataRequest(
    /** Runtime classpath JARs and class directories to scan. */
    val classpath: List<File>,
    /** Compiled project class directories (subset of or separate from [classpath]) for orphan/project rules. */
    val projectClassDirs: List<File> = emptyList(),
    /** Registers public no-arg constructors for unreferenced project classes. */
    val detectOrphanProjectClasses: Boolean = true,
    /** Registers public no-arg constructors for every project class that declares one. */
    val reflectionForProjectClasses: Boolean = false,
    /** Target Java feature version used to interpret multi-release JARs. */
    val targetJavaVersion: Int = DEFAULT_TARGET_JAVA_VERSION,
    /** Output directory receiving `reachability-metadata.json`. */
    val outputDir: File,
)

/** Output summary of [NucleusPackaging.analyzeGraalvmStaticMetadata]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmStaticMetadataResult(
    /** Total reflection entries written. */
    val reflectionTypes: Int,
    /** Total JNI entries written. */
    val jniTypes: Int,
    /** Total resource glob patterns written. */
    val bundles: Int,
    /** Entries contributed specifically by the orphan/project-class detector. */
    val projectClassEntries: Int,
)

/** Inputs for [NucleusPackaging.cleanupGraalvmMetadata]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmMetadataCleanupRequest(
    /** Runtime classpath JARs/dirs used for L1 baselines and class resolvability indexing. */
    val runtimeClasspath: List<File>,
    /** Feature version of the JDK `native-image` runs on. */
    val targetJavaVersion: Int = DEFAULT_TARGET_JAVA_VERSION,
    /** Resolved Oracle metadata repository directories (L2). */
    val metadataRepoDirs: List<File> = emptyList(),
    /** Additional metadata directories whose entries count as covered (static analysis, L1 output, etc.). */
    val staticAnalysisDirs: List<File> = emptyList(),
    /** Target operating system selecting L3 platform metadata. */
    val targetOs: TargetOs = TargetOs.current(),
    /** Optional entry-point class name treated as covered in the reflection baseline. */
    val mainClass: String? = null,
    /** Project GraalVM config directory containing `reachability-metadata.json`. */
    val configDir: File,
    /** Drops unresolvable survivor entries outside [exactReachabilityPackages] when `true`. */
    val removeUnresolvable: Boolean = false,
    /** Analyzes without rewriting `reachability-metadata.json` when `true`. */
    val dryRun: Boolean = false,
    /** Package prefixes protected from unresolvable removal (matching exact reachability scope). */
    val exactReachabilityPackages: List<String> = emptyList(),
    /** Optional build-tool hint appended when unresolvable entries are kept. */
    val removeUnresolvableHint: String? = null,
)

/** Summary counts produced by [NucleusPackaging.cleanupGraalvmMetadata]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmMetadataCleanupResult(
    /** Target `reachability-metadata.json` file inspected. */
    val targetFile: File,
    /** `true` when [GraalvmMetadataCleanupRequest.dryRun] prevented rewriting [targetFile]. */
    val dryRun: Boolean,
    /** Entries removed because L1/L2/L3/static baselines or main class covered them. */
    val baselineRemoved: Int = 0,
    /** Entries removed because they were missing from the classpath and `removeUnresolvable` was enabled. */
    val unresolvableRemoved: Int = 0,
    /** Kotlin mapped-type agent phantoms (`kotlin.Any`, `kotlin.Int`, ...) always removed. */
    val agentNoiseRemoved: Int = 0,
    /** Unresolvable entries kept for reporting. */
    val unresolvableKept: Int = 0,
    /** Unresolvable entries protected by `exactReachabilityPackages`. */
    val unresolvableExactProtected: Int = 0,
    /** Resolvable entries not covered by any managed baseline. */
    val keptResolvable: Int = 0,
) {
    /** Total entries removed (or that would be removed under dry run). */
    public val totalRemoved: Int
        get() = baselineRemoved + unresolvableRemoved + agentNoiseRemoved
}

/** Inputs for [NucleusPackaging.mergeAndDeduplicateGraalvmAgentMetadata]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmAgentMergeRequest(
    /** Output directory written by `-agentlib:native-image-agent`. */
    val agentOutputDir: File,
    /** Project GraalVM metadata directory merged into and deduplicated. */
    val targetDir: File,
    /** Runtime classpath JARs for L1 and `native-image.properties` deduplication. */
    val runtimeClasspath: List<File>,
    /** Target operating system selecting L3 platform metadata. */
    val targetOs: TargetOs = TargetOs.current(),
    /** Optional entry-point class name deduplicated from manual metadata. */
    val mainClass: String? = null,
    /** Extra managed metadata directories (L2 Oracle repo, static analysis, L1 output). */
    val extraMetadataDirs: List<File> = emptyList(),
)

/** Inputs for [NucleusPackaging.compileGraalvmWindowsResources]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmWindowsResourcesRequest(
    /** Resolved package name written into `VERSIONINFO` `InternalName`. */
    val packageName: String,
    /** Resolved Windows package version (numeric parts fill `FILEVERSION`/`PRODUCTVERSION`). */
    val packageVersion: String,
    /** Display name written into `FileDescription` and `ProductName`. */
    val displayName: String,
    /** Copyright notice written into `LegalCopyright`. */
    val copyright: String = "",
    /** Compiled executable base name (without `.exe`) written into `OriginalFilename`. */
    val imageName: String,
    /** Output `.res` file compiled by `rc.exe`. */
    val outputResFile: File,
    /** Optional Windows `.ico` icon file (falls back to bundled default Windows icon). */
    val iconFile: File? = null,
    /** Scratch directory for generated `.manifest` and `.rc` files. */
    val workDir: File = outputResFile.parentFile,
    /** Target CPU architecture used to locate `rc.exe`. */
    val targetArch: TargetArch = TargetArch.current(),
)

/** Inputs for [NucleusPackaging.buildGraalvmNativeImageArgs]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmCompileArgsRequest(
    /** Uber JAR passed to `-jar`. */
    val uberJar: File,
    /** Output executable path (without `.exe` on Windows) passed to `-o`. */
    val outputBinary: File,
    /** Resolved GraalVM installation home directory. */
    val graalvmHome: File,
    /** Ordered `-H:ConfigurationFileDirectories=` directories. */
    val configDirs: List<File>,
    /** Optional additional `-cp` JAR/directory entry placed before `-jar`. */
    val extraClasspath: File? = null,
    /** Optional entry-point class name (defaults to `config.mainClass`). */
    val mainClass: String? = null,
    /** Enables fast `-Ob` quick build mode. */
    val quickBuild: Boolean = false,
    /** PGO mode: `"auto"`, `"instrument"`, or `"off"`. */
    val pgoMode: String = "auto",
    /** Optional recorded `.iprof` file applied when [pgoMode] is `"auto"` and not [quickBuild]. */
    val pgoProfile: File? = null,
    /** Optional compiled macOS C stub object file linked via `-H:NativeLinkerOption=`. */
    val macOsStubObjFile: File? = null,
    /** Optional compiled Windows `.res` file linked with `/SUBSYSTEM:WINDOWS`. */
    val windowsResFile: File? = null,
    /** Runtime reporting mode name (`warn`, `exit`, `throw`) for exact reachability logs. */
    val missingRegistrationMode: String? = null,
    /** Extra native-image arguments placed right before `config.graalvm.buildArgs`. */
    val extraArgs: List<String> = emptyList(),
    /** Whether `--no-fallback` is explicitly emitted before optimization flags. */
    val includeNoFallback: Boolean = false,
    /** Target operating system (defaults to current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
    /** Target CPU architecture (defaults to current host architecture). */
    val targetArch: TargetArch = TargetArch.current(),
)

/** Inputs for [NucleusPackaging.stageGraalvmDistributable]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmStageDistributableRequest(
    /** Compiled native executable produced by `native-image`. */
    val compiledBinary: File,
    /** Flattened uber JAR used to extract Skiko/ICU native libraries when required. */
    val uberJar: File,
    /** Resolved GraalVM installation home directory. */
    val graalvmHome: File,
    /** Root output directory receiving `<macBundleName>.app` (macOS) or `<packageName>/` (Win/Linux). */
    val outputRootDir: File,
    /** Fallback application name when `packageName`/`appName` are unset. */
    val fallbackAppName: String,
    /** Optional unpacked Nucleus JNI native libraries copied beside the executable. */
    val unpackedNativesDir: File? = null,
    /** Optional application resources directory (raw root or pre-staged if [preparedAppResources]). */
    val appResourcesDir: File? = null,
    /** When `true`, [appResourcesDir] is copied flat as already prepared for the target OS/arch. */
    val preparedAppResources: Boolean = false,
    /** Optional executable/image base name override (defaults to `graalvm.imageName ?: packageName`). */
    val imageName: String? = null,
    /** Optional package version override (used for macOS `Info.plist` versions). */
    val packageVersion: String? = null,
    /** Optional macOS `CFBundleVersion` override. */
    val buildVersion: String? = null,
    /** Optional macOS `.app` bundle directory name override (without `.app`). */
    val macBundleName: String? = null,
    /** macOS `.appex` extensions to embed and sign inside `Contents/PlugIns/`. */
    val macAppExtensions: List<MacAppExtensionConfig> = emptyList(),
    /** Optional runtime JARs used to prepare `macOS.widgets` when [macAppExtensions] does not already embed it. */
    val runtimeJarsForWidgets: List<File> = emptyList(),
    /** Optional Windows C++ runtime directory override (defaults to `graalvm.windows.sourceDir` or MSVC locator). */
    val windowsCrtSourceDir: File? = null,
    /** Target operating system (defaults to current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
    /** Target CPU architecture (defaults to current host architecture). */
    val targetArch: TargetArch = TargetArch.current(),
)

/** Output of [NucleusPackaging.stageGraalvmDistributable]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmStageDistributableResult(
    /** Final staged native executable inside [distributableDir]. */
    val binary: File,
    /** Staged distributable directory (`<macBundleName>.app` on macOS or `<packageName>/` on Windows/Linux). */
    val distributableDir: File,
)

/** Inputs for [NucleusPackaging.assembleSandboxedGraalvmMacApp]. */
@ExperimentalNucleusPackagingApi
public data class SandboxedGraalvmMacAppRequest(
    /** Directory holding the regular `<bundleName>.app`. */
    val regularAppRoot: File,
    /** Bundle directory name (`<name>.app` or `<name>`). */
    val bundleName: String,
    /** Native executable name inside `Contents/MacOS/`. */
    val executableName: String,
    /** Compiled sandboxed native executable (`-R:-EnableSignalHandling`, sandboxed JARs). */
    val sandboxedBinary: File,
    /** Directory of third-party native libraries copied into `Contents/Frameworks/` and signed. */
    val nativeLibsDir: File,
    /** `nucleus-sandbox-manifest.properties` copied into `Contents/Resources/`. */
    val sandboxManifest: File,
    /** Output root directory receiving the assembled sandboxed `.app` bundle. */
    val destinationDir: File,
    /** Optional sandbox entitlements file (falls back to bundled default sandbox entitlements). */
    val entitlementsFile: File? = null,
    /** Optional provisioning profile copied to `Contents/embedded.provisionprofile`. */
    val provisioningProfile: File? = null,
    /** Minimum macOS version patched via `vtool`. */
    val minimumSystemVersion: String = "12.0",
    /** macOS SDK version patched via `vtool`. */
    val sdkVersion: String = "26.0",
)

/**
 * Inputs for [NucleusPackaging.prepareGraalvmMetadata], building L1 (library), L2 (Oracle
 * metadata repository), L3 (platform), static ASM bytecode analysis, and project resource
 * reachability metadata directories.
 */
@ExperimentalNucleusPackagingApi
public data class GraalvmMetadataRequest(
    /** Runtime classpath JARs to analyze and filter metadata for. */
    val jars: List<File>,
    /** Scratch working directory receiving generated metadata subdirectories. */
    val workDir: File,
    /** Optional entry-point class name injected into L3 platform metadata. */
    val mainClass: String? = null,
    /** Optional project resource directories scanned when `autoIncludeResources` is enabled. */
    val projectResourceDirs: List<File> = emptyList(),
    /** Optional compiled project class directories for orphan/project reflection analysis. */
    val projectClassDirs: List<File> = emptyList(),
    /** Optional user-maintained metadata directory appended to `-H:ConfigurationFileDirectories`. */
    val userMetadataDir: File? = null,
    /** Optional pre-downloaded Oracle GraalVM reachability metadata repository `.zip`. */
    val oracleMetadataRepoZip: File? = null,
    /** Target operating system (defaults to current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
    /**
     * Maven coordinates (`group:artifact:version`) of the runtime classpath, matched against the L2
     * Oracle repository in addition to those read from [jars] (Gradle / Maven cache paths, embedded
     * `pom.properties`). Pass them when the JARs carry none, for example after flattening; see
     * [NucleusPackaging.inferGraalvmArtifactCoordinates].
     */
    val artifactCoordinates: List<String> = emptyList(),
)

/** Collected GraalVM reachability metadata directories and summary statistics. */
@ExperimentalNucleusPackagingApi
public data class GraalvmMetadataBundle(
    /** Ordered metadata directories ready for `-H:ConfigurationFileDirectories=`. */
    val configDirs: List<File>,
    /** Number of L1 library metadata files matched against the classpath. */
    val l1Files: Int,
    /** Number of L2 Oracle repository library entries matched. */
    val l2MatchedLibraries: Int,
    /** Number of reflection types detected by static ASM analysis. */
    val staticReflectionTypes: Int,
    /** Number of JNI types detected by static ASM analysis. */
    val staticJniTypes: Int,
    /** Number of resource patterns detected by static ASM analysis. */
    val staticBundles: Int,
    /** Number of project resource entries generated. */
    val projectResourceCount: Int,
)

/**
 * Inputs for [NucleusPackaging.buildGraalvmNativeImage], compiling an uber JAR with `native-image`
 * and staging the distributable directory (binary + Nucleus natives + Skiko/GUI companion libs +
 * staged app resources + macOS/Windows/Linux post-processing).
 */
@ExperimentalNucleusPackagingApi
public data class GraalvmNativeImageRequest(
    /** Flattened uber JAR containing all runtime classes and resources. */
    val uberJar: File,
    /** Original individual runtime classpath JARs (used for L1/L2 metadata discovery). */
    val allJars: List<File>,
    /** Resolved GraalVM installation. */
    val toolchain: GraalvmToolchainInfo,
    /** Output root directory receiving `metadata/`, `compile/`, and `dist/`. */
    val outputDir: File,
    /** Fallback image name when `graalvm.imageName` and `nativeDistributions.packageName` are unset. */
    val fallbackImageName: String,
    /** Optional entry-point class name (defaults to `config.mainClass`). */
    val mainClass: String? = null,
    /** Optional project root directory used to resolve relative paths. */
    val projectDir: File? = null,
    /** Optional project resource directories scanned when `autoIncludeResources` is enabled. */
    val projectResourceDirs: List<File> = emptyList(),
    /** Optional compiled project class directories for orphan/project reflection analysis. */
    val projectClassDirs: List<File> = emptyList(),
    /** Optional user-maintained GraalVM metadata directory. */
    val userMetadataDir: File? = null,
    /** Optional pre-downloaded Oracle GraalVM reachability metadata repository `.zip`. */
    val oracleMetadataRepoZip: File? = null,
    /** Optional application resources source directory (staged layered into the distributable). */
    val appResourcesDir: File? = null,
    /** Enables fast `-Ob` quick build mode. */
    val quickBuild: Boolean = false,
    /** Enables `--pgo-instrument` (Oracle GraalVM only). */
    val pgoInstrument: Boolean = false,
    /** Optional collected `.iprof` profile file passed via `--pgo=` (Oracle GraalVM only). */
    val pgoProfile: File? = null,
    /** Adds `-R:-EnableSignalHandling` for macOS App Sandbox compatibility. */
    val sandboxedMac: Boolean = false,
    /** Target operating system (defaults to current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
    /** Target CPU architecture (defaults to current host architecture). */
    val targetArch: TargetArch = TargetArch.current(),
    /**
     * Maven coordinates (`group:artifact:version`) for L2 matching, as
     * [GraalvmMetadataRequest.artifactCoordinates].
     */
    val artifactCoordinates: List<String> = emptyList(),
)

/** Result of [NucleusPackaging.buildGraalvmNativeImage] and [NucleusPackaging.runGraalvmPgo]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmNativeImageResult(
    /** Final staged native executable inside [distributableDir]. */
    val binary: File,
    /** Staged distributable directory containing the native executable and companion libraries. */
    val distributableDir: File,
    /** Metadata bundle used during compilation. */
    val metadata: GraalvmMetadataBundle,
)

/** Inputs for [NucleusPackaging.runGraalvmTracingAgent]. */
@ExperimentalNucleusPackagingApi
public data class GraalvmAgentRequest(
    /** Flattened uber JAR to execute under the GraalVM tracing agent. */
    val uberJar: File,
    /** Resolved GraalVM installation providing `bin/java` with `native-image-agent`. */
    val toolchain: GraalvmToolchainInfo,
    /** Directory receiving merged reachability metadata (`config-merge-dir` or post-run merge). */
    val targetMetadataDir: File,
    /** Additional application CLI arguments appended after `config.args`. */
    val extraAppArgs: List<String> = emptyList(),
    /** Optional prepared application resources directory injected as `-Dnucleus.app.resources.dir`. */
    val appResourcesDir: File? = null,
    /** Fallback application name for macOS Dock (`-Dapple.awt.application.name`). */
    val fallbackAppName: String = "NucleusApp",
    /** Optional individual classpath JARs used to deduplicate agent output against L1/L3 baselines. */
    val runtimeClasspath: List<File> = emptyList(),
    /** Extra managed metadata dirs (L2 Oracle repo, static analysis, L1 output) for deduplication. */
    val extraMetadataDirs: List<File> = emptyList(),
    /** Target operating system (defaults to current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
)

/**
 * Inputs for [NucleusPackaging.runGraalvmPgo], running the 3-step Profile-Guided Optimization
 * pipeline (instrumented build -> workload execution -> PGO-optimized build).
 */
@ExperimentalNucleusPackagingApi
public data class GraalvmPgoRequest(
    /** Flattened uber JAR containing all runtime classes and resources. */
    val uberJar: File,
    /** Original individual runtime classpath JARs. */
    val allJars: List<File>,
    /** Resolved Oracle GraalVM installation. */
    val toolchain: GraalvmToolchainInfo,
    /** Output root directory receiving `pgo-instrument/`, `default.iprof`, and final `dist/`. */
    val outputDir: File,
    /** Fallback image name when `graalvm.imageName` and `nativeDistributions.packageName` are unset. */
    val fallbackImageName: String,
    /** Optional entry-point class name (defaults to `config.mainClass`). */
    val mainClass: String? = null,
    /** Optional project root directory used to resolve relative paths. */
    val projectDir: File? = null,
    /** Optional project resource directories. */
    val projectResourceDirs: List<File> = emptyList(),
    /** Optional compiled project class directories for orphan/project reflection analysis. */
    val projectClassDirs: List<File> = emptyList(),
    /** Optional user-maintained GraalVM metadata directory. */
    val userMetadataDir: File? = null,
    /** Optional pre-downloaded Oracle GraalVM reachability metadata repository `.zip`. */
    val oracleMetadataRepoZip: File? = null,
    /** Optional application resources source directory. */
    val appResourcesDir: File? = null,
    /** Additional application arguments passed to the instrumented workload run. */
    val extraAppArgs: List<String> = emptyList(),
    /** Target operating system (defaults to current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
    /** Target CPU architecture (defaults to current host architecture). */
    val targetArch: TargetArch = TargetArch.current(),
    /**
     * Maven coordinates (`group:artifact:version`) for L2 matching, as
     * [GraalvmMetadataRequest.artifactCoordinates].
     */
    val artifactCoordinates: List<String> = emptyList(),
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object GraalvmMetadataStep {
    fun filterLibraryMetadataStep(
        jars: List<File>,
        targetJavaVersion: Int,
        headless: Boolean,
        outputDir: File,
        services: PackagingServices,
    ): GraalvmLibraryMetadataResult {
        val result =
            filterLibraryMetadata(
                classpathFiles = jars,
                targetJavaVersion = targetJavaVersion,
                headless = headless,
                outputDir = outputDir,
                logger = services.logger,
            )
        return GraalvmLibraryMetadataResult(
            includedCount = result.includedCount,
            skippedCount = result.skippedCount,
        )
    }

    fun resolveOracleRepoStep(
        config: PackagingConfig,
        jars: List<File>,
        zipFile: File?,
        outputDir: File,
        outputDirsFile: File?,
        services: PackagingServices,
        extraCoordinates: List<String> = emptyList(),
    ): List<File> {
        val repoCfg = config.graalvm.metadataRepository
        outputDirsFile?.parentFile?.mkdirs()
        if (!repoCfg.enabled) {
            outputDirsFile?.writeText("")
            return emptyList()
        }
        val effectiveZip =
            zipFile?.takeIf { it.isFile }
                ?: repoCfg.localZip?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
        if (effectiveZip == null) {
            services.logger.warn("GraalVM reachability metadata repository ZIP not found")
            outputDirsFile?.writeText("")
            return emptyList()
        }
        val artifacts =
            (discoverMavenArtifactCoordinates(jars) + parseArtifactCoordinateStrings(extraCoordinates))
                .distinctBy { "${it.group}:${it.name}" }
        if (artifacts.isEmpty()) {
            services.logger.info("No runtime artifacts found, skipping metadata repository resolution")
            outputDirsFile?.writeText("")
            return emptyList()
        }
        val dirs =
            resolveMetadataRepositoryFromArtifacts(
                zipFile = effectiveZip,
                version = repoCfg.version,
                excludedModules = repoCfg.excludedModules,
                moduleToConfigVersion = repoCfg.moduleToConfigVersion,
                artifacts = artifacts,
                outputDir = outputDir,
                logger = services.logger,
            )
        outputDirsFile?.writeText(dirs.joinToString("\n") { it.absolutePath })
        if (dirs.isNotEmpty()) {
            services.logger.lifecycle(
                "Resolved ${dirs.size} metadata entries from Oracle repository v${repoCfg.version}",
            )
        }
        return dirs
    }

    fun writePlatformMetadataStep(
        config: PackagingConfig,
        outputDir: File,
        mainClass: String?,
        targetOs: TargetOs,
        services: PackagingServices,
    ): File {
        val effectiveMain = mainClass ?: config.mainClass
        writePlatformMetadata(
            platform = targetOs.id,
            outputDir = outputDir,
            mainClass = effectiveMain,
            headless = config.graalvm.headless,
        )
        val headlessSuffix = if (config.graalvm.headless) ", headless" else ""
        services.logger.lifecycle("Platform metadata (${targetOs.id}$headlessSuffix) written to: $outputDir")
        return outputDir
    }

    fun analyzeStaticMetadataStep(
        request: GraalvmStaticMetadataRequest,
        services: PackagingServices,
    ): GraalvmStaticMetadataResult {
        request.outputDir.mkdirs()
        val classpathEntries = request.classpath.filter { it.exists() }
        val jars = classpathEntries.filter { it.name.endsWith(".jar") }
        val classDirs = classpathEntries.filter { it.isDirectory }
        if (jars.isEmpty() && classDirs.isEmpty()) {
            services.logger.info("No JARs or class directories to analyze for static metadata")
            File(request.outputDir, "reachability-metadata.json").writeText("{}\n")
            return GraalvmStaticMetadataResult(0, 0, 0, 0)
        }

        services.logger.lifecycle(
            "Static bytecode analysis: scanning ${jars.size} JARs" +
                if (classDirs.isNotEmpty()) " + ${classDirs.size} class directories" else "",
        )

        val projectDirs = request.projectClassDirs.filter { it.isDirectory && it.exists() }
        val result =
            BytecodeAnalyzer.analyzeClasspath(
                files = classpathEntries,
                projectClassDirs = projectDirs,
                detectOrphanProjectClasses = request.detectOrphanProjectClasses,
                reflectionForProjectClasses = request.reflectionForProjectClasses,
                targetJavaVersion = request.targetJavaVersion,
            )

        val projectEntries = result.projectClassEntries
        if (request.detectOrphanProjectClasses || request.reflectionForProjectClasses) {
            val tag = if (request.reflectionForProjectClasses) "project-class" else "orphan"
            logProjectEntries(tag, projectEntries, services.logger)
        }

        val allReflection = result.allReflectionEntries
        val jniEntries = result.jniEntries
        val resources = result.resourcePatterns

        services.logger.lifecycle(
            "Static analysis found: " +
                "${allReflection.size} reflection, " +
                "${jniEntries.size} JNI, " +
                "${resources.size} resource entries" +
                if (projectEntries.isNotEmpty()) " (${projectEntries.size} from project-class detector)" else "",
        )

        val json = buildReachabilityMetadataJson(allReflection, jniEntries, resources)
        File(request.outputDir, "reachability-metadata.json").writeText(json)
        services.logger.lifecycle("Static metadata written to: ${request.outputDir}")

        return GraalvmStaticMetadataResult(
            reflectionTypes = allReflection.size,
            jniTypes = jniEntries.size,
            bundles = resources.size,
            projectClassEntries = projectEntries.size,
        )
    }

    fun prepareMetadata(
        config: PackagingConfig,
        request: GraalvmMetadataRequest,
        services: PackagingServices,
    ): GraalvmMetadataBundle {
        val gcfg = config.graalvm
        cleanDir(request.workDir)
        val configDirs = mutableListOf<File>()

        val l1Dir = request.workDir.resolve("l1-library")
        val l1Result =
            filterLibraryMetadataStep(
                jars = request.jars,
                targetJavaVersion = gcfg.javaLanguageVersion,
                headless = gcfg.headless,
                outputDir = l1Dir,
                services = services,
            )
        if (l1Result.includedCount > 0) configDirs += l1Dir

        val l2Dirs =
            resolveOracleRepoStep(
                config = config,
                jars = request.jars,
                zipFile = request.oracleMetadataRepoZip,
                outputDir = request.workDir.resolve("l2-oracle-repo"),
                outputDirsFile = null,
                services = services,
                extraCoordinates = request.artifactCoordinates,
            )
        configDirs += l2Dirs

        val l3Dir = request.workDir.resolve("l3-platform")
        writePlatformMetadataStep(
            config = config,
            outputDir = l3Dir,
            mainClass = request.mainClass ?: config.mainClass,
            targetOs = request.targetOs,
            services = services,
        )
        if (l3Dir.resolve("reachability-metadata.json").isFile) configDirs += l3Dir

        val staticDir = request.workDir.resolve("static-analysis")
        val staticStats =
            analyzeStaticMetadataStep(
                request =
                    GraalvmStaticMetadataRequest(
                        classpath = request.jars + request.projectClassDirs,
                        projectClassDirs = request.projectClassDirs,
                        detectOrphanProjectClasses = gcfg.detectOrphanProjectClasses,
                        reflectionForProjectClasses = gcfg.reflectionForProjectClasses,
                        targetJavaVersion = gcfg.javaLanguageVersion,
                        outputDir = staticDir,
                    ),
                services = services,
            )
        configDirs += staticDir

        var resourceCount = 0
        if (gcfg.autoIncludeResources && request.projectResourceDirs.isNotEmpty()) {
            val resDir = request.workDir.resolve("project-resources")
            resourceCount = generateProjectResourceMetadata(request.projectResourceDirs, resDir, services.logger)
            if (resourceCount > 0) configDirs += resDir
        }

        if (request.userMetadataDir != null && request.userMetadataDir.isDirectory) {
            configDirs += request.userMetadataDir
        }

        services.logger.lifecycle(
            "GraalVM metadata ready: L1=${l1Result.includedCount}, L2=${l2Dirs.size}, " +
                "static(reflect=${staticStats.reflectionTypes}, jni=${staticStats.jniTypes}, " +
                "bundles=${staticStats.bundles}), resources=$resourceCount",
        )
        return GraalvmMetadataBundle(
            configDirs = configDirs,
            l1Files = l1Result.includedCount,
            l2MatchedLibraries = l2Dirs.size,
            staticReflectionTypes = staticStats.reflectionTypes,
            staticJniTypes = staticStats.jniTypes,
            staticBundles = staticStats.bundles,
            projectResourceCount = resourceCount,
        )
    }

    fun generateProjectResourcesStep(
        resourceDirs: List<File>,
        outputDir: File,
        services: PackagingServices,
    ): Int = generateProjectResourceMetadata(resourceDirs, outputDir, services.logger)

    fun cleanupMetadata(
        request: GraalvmMetadataCleanupRequest,
        services: PackagingServices,
    ): GraalvmMetadataCleanupResult = GraalvmMetadataCleanup.run(request, services.logger)

    private fun logProjectEntries(
        tag: String,
        entries: Set<ReflectionEntry>,
        logger: NucleusLogger,
    ) {
        logger.lifecycle(
            "Project-class detector ($tag): ${entries.size} entr" + if (entries.size == 1) "y" else "ies",
        )
        val limit = if (tag == "project-class") MAX_LOGGED_PROJECT_CLASSES else Int.MAX_VALUE
        val sorted = entries.sortedBy { it.type }
        for (entry in sorted.take(limit)) {
            logger.lifecycle("[$tag] ${entry.type}")
        }
        if (sorted.size > limit) {
            logger.lifecycle("[$tag] … and ${sorted.size - limit} more")
        }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object GraalvmNativeImageStep {
    fun build(
        config: PackagingConfig,
        request: GraalvmNativeImageRequest,
        services: PackagingServices,
    ): GraalvmNativeImageResult {
        val gcfg = config.graalvm
        val graal = request.toolchain
        val edition = if (graal.isOracle) "Oracle" else "Community"
        services.logger.lifecycle("Using GraalVM at ${graal.home.absolutePath} ($edition ${graal.version.orEmpty()})")

        val metadata =
            GraalvmMetadataStep.prepareMetadata(
                config = config,
                request =
                    GraalvmMetadataRequest(
                        jars = request.allJars,
                        workDir = request.outputDir.resolve("metadata"),
                        mainClass = request.mainClass ?: config.mainClass,
                        projectResourceDirs = request.projectResourceDirs,
                        projectClassDirs = request.projectClassDirs,
                        userMetadataDir = request.userMetadataDir,
                        oracleMetadataRepoZip = request.oracleMetadataRepoZip,
                        targetOs = request.targetOs,
                        artifactCoordinates = request.artifactCoordinates,
                    ),
                services = services,
            )

        val imageName = resolveImageName(config, request.fallbackImageName)
        val compileDir = request.outputDir.resolve("compile").apply { mkdirs() }
        val strippedUberJar = compileDir.resolve("stripped-app.jar")
        val unpackedLibsDir = compileDir.resolve("nucleus-libs")
        AppImageStep.unpackNucleusNatives(
            jars = listOf(request.uberJar),
            mainJar = request.uberJar,
            outJarsDir = compileDir,
            nativesDir = unpackedLibsDir,
            targetOs = request.targetOs,
            targetArch = request.targetArch,
            services = services,
            droppedEntries = skikoEntriesDroppedFromImage(request.targetOs.toInternalOs(), gcfg.headless),
            requireBundledMarker = false,
            singleOutputJar = strippedUberJar,
        )

        val stubObjFile =
            if (request.targetOs == TargetOs.MacOS) {
                compileMacOsStubs(
                    config,
                    compileDir.resolve("cursor_stub.o"),
                    compileDir,
                    request.projectDir,
                    services,
                )
            } else {
                null
            }
        val windowsResFile = compileWindowsResForBuild(config, request, imageName, compileDir, services)
        val args =
            buildNativeImageArgs(
                config = config,
                request =
                    GraalvmCompileArgsRequest(
                        uberJar = strippedUberJar,
                        outputBinary = compileDir.resolve(imageName),
                        graalvmHome = graal.home,
                        configDirs = metadata.configDirs,
                        mainClass = request.mainClass ?: config.mainClass,
                        quickBuild = request.quickBuild,
                        pgoMode = if (request.pgoInstrument) "instrument" else "auto",
                        pgoProfile = request.pgoProfile,
                        macOsStubObjFile = stubObjFile,
                        windowsResFile = windowsResFile,
                        extraArgs = if (request.sandboxedMac) listOf("-R:-EnableSignalHandling") else emptyList(),
                        targetOs = request.targetOs,
                        targetArch = request.targetArch,
                    ),
                services = services,
            )
        val compiledBinary = invokeNativeImageCompile(config, request, imageName, compileDir, args, services)

        val staged =
            stageDistributable(
                config = config,
                request =
                    GraalvmStageDistributableRequest(
                        compiledBinary = compiledBinary,
                        uberJar = request.uberJar,
                        unpackedNativesDir = unpackedLibsDir,
                        graalvmHome = graal.home,
                        outputRootDir = request.outputDir.resolve("dist"),
                        fallbackAppName = request.fallbackImageName,
                        appResourcesDir = request.appResourcesDir,
                        preparedAppResources = false,
                        imageName = imageName,
                        runtimeJarsForWidgets = request.allJars,
                        windowsCrtSourceDir =
                            gcfg.windows.sourceDir?.takeIf { it.isNotBlank() }?.let { path ->
                                if (request.projectDir != null) resolvePath(request.projectDir, path) else File(path)
                            },
                        targetOs = request.targetOs,
                        targetArch = request.targetArch,
                    ),
                services = services,
            )
        services.logger.lifecycle("GraalVM native distributable ready: ${staged.binary.absolutePath}")
        return GraalvmNativeImageResult(staged.binary, staged.distributableDir, metadata)
    }

    private fun invokeNativeImageCompile(
        config: PackagingConfig,
        request: GraalvmNativeImageRequest,
        imageName: String,
        compileDir: File,
        args: List<String>,
        services: PackagingServices,
    ): File {
        val gcfg = config.graalvm
        val graal = request.toolchain
        val cmdArgs = formatCommandArgs(args, compileDir.resolve("native-image.args"), request.targetOs)
        val env =
            buildMap {
                put("GRAALVM_HOME", graal.home.absolutePath)
                put("JAVA_HOME", graal.home.absolutePath)
                if (request.targetOs == TargetOs.MacOS) {
                    put("MACOSX_DEPLOYMENT_TARGET", gcfg.macOS.minimumSystemVersion)
                }
            }
        services.logger.lifecycle(
            "Compiling GraalVM native-image '$imageName' (headless=${gcfg.headless}, quick=${request.quickBuild})...",
        )
        val execRes =
            services.processExecutor.exec(
                command = listOf(graal.nativeImage.absolutePath) + cmdArgs,
                workingDir = compileDir,
                environment = env,
            )
        if (!execRes.succeeded) {
            error("native-image failed with exit code ${execRes.exitCode}:\n${execRes.output.trim()}")
        }
        val exeExt = if (request.targetOs == TargetOs.Windows) ".exe" else ""
        val compiledBinary = compileDir.resolve("$imageName$exeExt")
        check(compiledBinary.isFile) {
            "native-image succeeded but expected binary was not found: ${compiledBinary.absolutePath}"
        }
        return compiledBinary
    }

    fun agentJvmArgs(
        config: PackagingConfig,
        appResourcesDir: File?,
        agentOutputDir: File,
        fallbackAppName: String,
        targetOs: TargetOs = TargetOs.current(),
    ): List<String> =
        buildList {
            addAll(CoreGraalvmPackaging.GRAALVM_DEFAULT_JVM_ARGS)
            addAll(
                config.jvmArgs.filter { arg ->
                    !arg.startsWith("-splash:\$APPDIR/") &&
                        !arg.startsWith("-D$APP_EXECUTABLE_TYPE=") &&
                        !arg.startsWith("-D$APP_RESOURCES_DIR=")
                },
            )
            if (appResourcesDir != null) {
                add("-D$APP_RESOURCES_DIR=${appResourcesDir.absolutePath}")
            }
            if (targetOs == TargetOs.MacOS) {
                val dockName =
                    config.nativeDistributions.appName
                        ?: config.nativeDistributions.packageName
                        ?: fallbackAppName
                add("-Dapple.awt.application.name=$dockName")
            }
            agentOutputDir.mkdirs()
            add("-agentlib:native-image-agent=config-output-dir=${agentOutputDir.absolutePath}")
        }

    fun mergeAndDeduplicateAgentMetadata(
        request: GraalvmAgentMergeRequest,
        services: PackagingServices,
    ) {
        mergeReachabilityMetadata(request.agentOutputDir, request.targetDir)
        AGENT_INDIVIDUAL_CONFIG_FILES.forEach { fileName ->
            mergeJsonArrayConfig(
                agentFile = File(request.agentOutputDir, fileName),
                targetFile = File(request.targetDir, fileName),
            )
        }
        deduplicateAgainstLibraryMetadata(
            classpathFiles = request.runtimeClasspath,
            targetDir = request.targetDir,
            platformName = request.targetOs.id,
            mainClass = request.mainClass,
            extraMetadataDirs = request.extraMetadataDirs,
        )
        services.logger.lifecycle("Native-image agent config merged into: ${request.targetDir}")
    }

    fun runAgent(
        config: PackagingConfig,
        request: GraalvmAgentRequest,
        services: PackagingServices,
    ) {
        request.targetMetadataDir.mkdirs()
        val javaBin = jvmToolPath("java", request.toolchain.home)
        val useMergeDir = request.runtimeClasspath.isEmpty() && request.extraMetadataDirs.isEmpty()
        val args =
            if (useMergeDir) {
                buildList {
                    add("-agentlib:native-image-agent=config-merge-dir=${request.targetMetadataDir.absolutePath}")
                    addAll(config.jvmArgs)
                    addAll(config.graalvm.jvmArgs)
                    add("-jar")
                    add(request.uberJar.absolutePath)
                    addAll(config.args)
                    addAll(request.extraAppArgs)
                }
            } else {
                val agentTempDir = request.targetMetadataDir.resolve(".agent-output")
                cleanDir(agentTempDir)
                buildList {
                    addAll(
                        agentJvmArgs(
                            config = config,
                            appResourcesDir = request.appResourcesDir,
                            agentOutputDir = agentTempDir,
                            fallbackAppName = request.fallbackAppName,
                            targetOs = request.targetOs,
                        ),
                    )
                    addAll(config.graalvm.jvmArgs)
                    add("-jar")
                    add(request.uberJar.absolutePath)
                    addAll(config.args)
                    addAll(request.extraAppArgs)
                }
            }
        services.logger.lifecycle("Running GraalVM tracing agent -> ${request.targetMetadataDir.absolutePath}")
        val res = services.processExecutor.exec(listOf(javaBin.absolutePath) + args, null, emptyMap())
        if (!res.succeeded) {
            error("GraalVM tracing agent exited with code ${res.exitCode}:\n${res.output.trim()}")
        }
        if (!useMergeDir) {
            val agentTempDir = request.targetMetadataDir.resolve(".agent-output")
            mergeAndDeduplicateAgentMetadata(
                request =
                    GraalvmAgentMergeRequest(
                        agentOutputDir = agentTempDir,
                        targetDir = request.targetMetadataDir,
                        runtimeClasspath = request.runtimeClasspath,
                        targetOs = request.targetOs,
                        mainClass = config.mainClass,
                        extraMetadataDirs = request.extraMetadataDirs,
                    ),
                services = services,
            )
            agentTempDir.deleteRecursively()
        }
    }

    fun runPgo(
        config: PackagingConfig,
        request: GraalvmPgoRequest,
        services: PackagingServices,
    ): GraalvmNativeImageResult {
        val baseReq =
            GraalvmNativeImageRequest(
                uberJar = request.uberJar,
                allJars = request.allJars,
                toolchain = request.toolchain,
                outputDir = request.outputDir.resolve("pgo-instrument"),
                fallbackImageName = request.fallbackImageName,
                mainClass = request.mainClass,
                projectDir = request.projectDir,
                projectResourceDirs = request.projectResourceDirs,
                projectClassDirs = request.projectClassDirs,
                userMetadataDir = request.userMetadataDir,
                oracleMetadataRepoZip = request.oracleMetadataRepoZip,
                appResourcesDir = request.appResourcesDir,
                pgoInstrument = true,
                targetOs = request.targetOs,
                targetArch = request.targetArch,
                artifactCoordinates = request.artifactCoordinates,
            )
        val instrumented = build(config, baseReq, services)
        val configuredProfile =
            config.graalvm.pgo.profile?.let { path ->
                if (request.projectDir != null) resolvePath(request.projectDir, path) else File(path)
            }
        val profileFile = configuredProfile ?: request.outputDir.resolve("default.iprof")
        profileFile.parentFile?.mkdirs()

        val runArgs = listOf("-XX:ProfilesDumpFile=${profileFile.absolutePath}") + config.args + request.extraAppArgs
        services.logger.lifecycle("Running instrumented binary to record PGO profile -> ${profileFile.absolutePath}")
        val runRes =
            services.processExecutor.exec(
                command = listOf(instrumented.binary.absolutePath) + runArgs,
                workingDir = instrumented.distributableDir,
                environment = emptyMap(),
            )
        if (!runRes.succeeded) {
            error("PGO workload run failed with exit code ${runRes.exitCode}:\n${runRes.output.trim()}")
        }
        check(profileFile.isFile) {
            "Instrumented binary exited without writing PGO profile at ${profileFile.absolutePath}"
        }
        return build(
            config = config,
            request =
                baseReq.copy(
                    outputDir = request.outputDir,
                    pgoInstrument = false,
                    pgoProfile = profileFile,
                ),
            services = services,
        )
    }

    fun compileMacOsStubs(
        config: PackagingConfig,
        outputObjFile: File,
        workDir: File = outputObjFile.parentFile,
        projectDir: File? = null,
        services: PackagingServices,
    ): File {
        val cStubsSrc =
            config.graalvm.macOS.cStubsSrc?.takeIf { it.isNotBlank() }?.let { path ->
                if (projectDir != null) resolvePath(projectDir, path) else File(path)
            }
        return CoreGraalvmPackaging.compileMacOsStubs(
            cStubsSrc = cStubsSrc,
            outputObjFile = outputObjFile,
            workDir = workDir,
            exec = services.processExecutor,
        )
    }

    fun compileWindowsResources(
        request: GraalvmWindowsResourcesRequest,
        services: PackagingServices,
    ): File =
        CoreGraalvmPackaging.compileWindowsResources(
            iconFile = request.iconFile,
            packageVersion = request.packageVersion,
            packageName = request.packageName,
            displayName = request.displayName,
            copyright = request.copyright,
            imageName = request.imageName,
            outputResFile = request.outputResFile,
            workDir = request.workDir,
            targetArch = request.targetArch.toInternalArch(),
            exec = services.processExecutor,
        )

    fun buildNativeImageArgs(
        config: PackagingConfig,
        request: GraalvmCompileArgsRequest,
        services: PackagingServices,
    ): List<String> {
        val gcfg = config.graalvm
        val logger = services.logger
        val isOracle = isOracleGraalvmInstallation(request.graalvmHome)
        val graalVersion = graalvmVersionOf(request.graalvmHome)
        val march =
            gcfg.march ?: if (request.targetOs == TargetOs.MacOS && request.targetArch == TargetArch.Arm64) {
                NativeImageMarch.NATIVE
            } else {
                NativeImageMarch.COMPATIBILITY
            }
        return buildList {
            if (request.extraClasspath != null) {
                add("-cp")
                add(request.extraClasspath.absolutePath)
            }
            add("-jar")
            add(request.uberJar.absolutePath)
            add("-o")
            add(request.outputBinary.absolutePath)
            add("-march=${march.flag}")
            if (request.includeNoFallback) add("--no-fallback")

            appendOptimizationArgs(gcfg, request.quickBuild, isOracle, logger)
            if (gcfg.allCharsets) add("-H:+AddAllCharsets")
            add("--enable-native-access=ALL-UNNAMED")
            // graalvm-runtime's BuildTimeProperties reads nucleus.graalvm.headless at build time to set
            // java.awt.headless at run time. The builder JVM always runs with java.awt.headless=true,
            // so that property cannot carry the choice (#1025).
            if (gcfg.headless) {
                add("-Djava.awt.headless=true")
                add("-Dnucleus.graalvm.headless=true")
            }

            appendMemoryAndGcArgs(gcfg, request, isOracle, graalVersion, logger)
            appendOracleAndPgoArgs(gcfg, request, isOracle, logger)
            appendExactReachabilityArgs(gcfg, request.mainClass ?: config.mainClass, request, logger)

            if (request.targetOs == TargetOs.MacOS) {
                add("-H:NativeLinkerOption=-mmacosx-version-min=${gcfg.macOS.minimumSystemVersion}")
            }
            if (request.macOsStubObjFile != null) {
                add("-H:NativeLinkerOption=${request.macOsStubObjFile.absolutePath}")
            }
            if (request.windowsResFile != null) {
                add("-H:NativeLinkerOption=${request.windowsResFile.absolutePath}")
                add("-H:NativeLinkerOption=/SUBSYSTEM:WINDOWS")
                add("-H:NativeLinkerOption=/ENTRY:mainCRTStartup")
            }

            for (dir in request.configDirs) {
                if (dir.exists()) {
                    add("-H:ConfigurationFileDirectories=${dir.absolutePath}")
                }
            }
            addAll(request.extraArgs)
            addAll(gcfg.buildArgs)
        }
    }

    internal fun buildNativeImageArgs(
        config: PackagingConfig,
        request: GraalvmNativeImageRequest,
        outputBinary: File,
        metadata: GraalvmMetadataBundle,
        logger: NucleusLogger,
    ): List<String> =
        buildNativeImageArgs(
            config = config,
            request =
                GraalvmCompileArgsRequest(
                    uberJar = request.uberJar,
                    outputBinary = outputBinary,
                    graalvmHome = request.toolchain.home,
                    configDirs = metadata.configDirs,
                    mainClass = request.mainClass ?: config.mainClass,
                    quickBuild = request.quickBuild,
                    pgoMode = if (request.pgoInstrument) "instrument" else "auto",
                    pgoProfile = request.pgoProfile,
                    extraArgs = if (request.sandboxedMac) listOf("-R:-EnableSignalHandling") else emptyList(),
                    targetOs = request.targetOs,
                    targetArch = request.targetArch,
                ),
            services = PackagingServices(logger = logger),
        )

    fun formatCommandArgs(
        args: List<String>,
        argFile: File,
        targetOs: TargetOs = TargetOs.current(),
    ): List<String> =
        if (targetOs == TargetOs.Windows) {
            CoreArgFile.writeArgFile(argFile, args)
            listOf("@${argFile.absolutePath}")
        } else {
            args
        }

    fun exactReachabilityPackages(
        config: PackagingConfig,
        mainClass: String? = config.mainClass,
    ): List<String> =
        dev.nucleusframework.desktop.application.internal
            .resolveExactReachabilityPackages(toExactSetting(config.graalvm), mainClass)
            .first

    fun exactRuntimeArgs(
        config: PackagingConfig,
        mainClass: String?,
        missingRegistrationMode: String?,
    ): List<String> {
        val reportingMode = MissingRegistrationReportingMode.parse(missingRegistrationMode)
        val packages = exactReachabilityPackages(config, mainClass)
        return if (packages.isNotEmpty()) listOf(reportingMode.runtimeFlag) else emptyList()
    }

    fun stageDistributable(
        config: PackagingConfig,
        request: GraalvmStageDistributableRequest,
        services: PackagingServices,
    ): GraalvmStageDistributableResult = GraalvmDistributableStaging.stage(config, request, services)

    fun assembleSandboxedMacApp(
        request: SandboxedGraalvmMacAppRequest,
        services: PackagingServices,
    ): File =
        CoreGraalvmMacPackaging.assembleSandboxedMacApp(
            regularAppRoot = request.regularAppRoot,
            bundleName = request.bundleName,
            executableName = request.executableName,
            sandboxedBinary = request.sandboxedBinary,
            nativeLibsDir = request.nativeLibsDir,
            sandboxManifest = request.sandboxManifest,
            entitlementsFile = request.entitlementsFile,
            provisioningProfile = request.provisioningProfile,
            minimumSystemVersion = request.minimumSystemVersion,
            sdkVersion = request.sdkVersion,
            destinationDir = request.destinationDir,
            exec = services.processExecutor,
            logger = services.logger,
        )

    private fun compileWindowsResForBuild(
        config: PackagingConfig,
        request: GraalvmNativeImageRequest,
        imageName: String,
        compileDir: File,
        services: PackagingServices,
    ): File? {
        if (request.targetOs != TargetOs.Windows) return null
        val pkgName = resolvedOsPackageName(config, request.fallbackImageName, request.targetOs)
        val pkgVersion = resolveOsPackageVersion(config, request.targetOs)
        val displayName = config.nativeDistributions.appName ?: pkgName
        val customIcon =
            config.nativeDistributions.windows.iconFile
                ?.takeIf { it.isNotBlank() }
                ?.let { path -> if (request.projectDir != null) resolvePath(request.projectDir, path) else File(path) }
        return compileWindowsResources(
            request =
                GraalvmWindowsResourcesRequest(
                    packageName = pkgName,
                    packageVersion = pkgVersion,
                    displayName = displayName,
                    copyright = config.nativeDistributions.copyright.orEmpty(),
                    imageName = imageName,
                    outputResFile = compileDir.resolve("icon.res"),
                    iconFile = customIcon,
                    workDir = compileDir,
                    targetArch = request.targetArch,
                ),
            services = services,
        )
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private object GraalvmDistributableStaging {
    fun stage(
        config: PackagingConfig,
        request: GraalvmStageDistributableRequest,
        services: PackagingServices,
    ): GraalvmStageDistributableResult {
        val imageName =
            request.imageName?.takeIf { it.isNotBlank() }
                ?: resolveImageName(config, request.fallbackAppName)
        val os = request.targetOs
        val pkgVersion =
            request.packageVersion?.takeIf { it.isNotBlank() }
                ?: resolveOsPackageVersion(config, os)

        if (os == TargetOs.MacOS) {
            return stageMac(config, request, imageName, pkgVersion, services)
        }
        return stageDesktop(config, request, imageName, services)
    }

    private fun stageMac(
        config: PackagingConfig,
        request: GraalvmStageDistributableRequest,
        imageName: String,
        pkgVersion: String,
        services: PackagingServices,
    ): GraalvmStageDistributableResult {
        val shortVersion = pkgVersion.withoutSemVerSuffix()
        val macBundleName =
            request.macBundleName?.takeIf { it.isNotBlank() }
                ?: dev.nucleusframework.desktop.application.internal.resolveMacBundleName(
                    bundleName = config.nativeDistributions.macOS.bundleName,
                    appName = config.nativeDistributions.appName,
                    packageName =
                        config.nativeDistributions.macOS.packageName
                            ?: config.nativeDistributions.packageName,
                    fallback = request.fallbackAppName,
                )
        val bundleDisplayName =
            config.nativeDistributions.appName
                ?: config.nativeDistributions.packageName
                ?: request.fallbackAppName
        val buildVersion =
            request.buildVersion?.takeIf { it.isNotBlank() }
                ?: config.nativeDistributions.macOS.packageBuildVersion
                ?: shortVersion
        val extensions = resolveEffectiveMacExtensions(config, request, services)
        val stagedBinary =
            CoreGraalvmMacPackaging.stageMacOsAppBundle(
                config = config,
                graalHome = request.graalvmHome,
                compiledBinary = request.compiledBinary,
                uberJar = request.uberJar,
                unpackedLibsDir = request.unpackedNativesDir ?: File("__missing__"),
                appResourcesDir = request.appResourcesDir,
                preparedAppResources = request.preparedAppResources,
                outputRootDir = request.outputRootDir,
                imageName = imageName,
                macBundleName = macBundleName,
                bundleDisplayName = bundleDisplayName,
                shortVersion = shortVersion,
                buildVersion = buildVersion,
                arch = request.targetArch.toInternalArch(),
                macAppExtensions = extensions,
                exec = services.processExecutor,
                logger = services.logger,
            )
        return GraalvmStageDistributableResult(
            binary = stagedBinary,
            distributableDir = request.outputRootDir.resolve("$macBundleName.app"),
        )
    }

    private fun stageDesktop(
        config: PackagingConfig,
        request: GraalvmStageDistributableRequest,
        imageName: String,
        services: PackagingServices,
    ): GraalvmStageDistributableResult {
        val os = request.targetOs
        val internalOs = os.toInternalOs()
        val internalArch = request.targetArch.toInternalArch()
        val pkgName = resolvedOsPackageName(config, request.fallbackAppName, os)
        val distDir = request.outputRootDir.resolve(pkgName)
        cleanDir(distDir)

        val binaryFileName = if (os == TargetOs.Windows) "$imageName.exe" else imageName
        val destBinary = distDir.resolve(binaryFileName)
        request.compiledBinary.copyTo(destBinary, overwrite = true)
        destBinary.setExecutable(true, false)

        if (request.unpackedNativesDir != null && request.unpackedNativesDir.isDirectory) {
            copyTree(request.unpackedNativesDir, distDir)
        }
        stageResources(request, distDir, internalOs, internalArch)

        val headless = config.graalvm.headless
        if (!headless) {
            CoreGraalvmPackaging.copyGuiCompanionLibs(
                request.graalvmHome,
                distDir,
                os = internalOs,
                nativeImageOutputDir = request.compiledBinary.parentFile,
            )
        }
        if (shipsSkikoBesideExecutable(internalOs, headless)) {
            CoreGraalvmPackaging.extractSkikoAndIcuForGraalvm(
                request.uberJar,
                distDir,
                os = internalOs,
                arch = internalArch,
            )
        }
        if (os == TargetOs.Windows && config.graalvm.windows.bundleCRuntime) {
            val dlls = config.graalvm.windows.dlls
            val sourceDir =
                request.windowsCrtSourceDir
                    ?: config.graalvm.windows.sourceDir?.takeIf { it.isNotBlank() }?.let(::File)
            CoreGraalvmPackaging.bundleWindowsCRuntime(
                dlls = dlls,
                sourceDir = sourceDir,
                graalHome = request.graalvmHome,
                outputDir = distDir,
                archId = internalArch.id,
                logger = services.logger,
            )
        }
        if (os == TargetOs.Linux) {
            CoreGraalvmPackaging.patchLinuxBinaryAndLibs(destBinary, distDir, services.processExecutor)
        }
        return GraalvmStageDistributableResult(binary = destBinary, distributableDir = distDir)
    }

    private fun stageResources(
        request: GraalvmStageDistributableRequest,
        distDir: File,
        internalOs: dev.nucleusframework.internal.utils.OS,
        internalArch: dev.nucleusframework.internal.utils.Arch,
    ) {
        val dir = request.appResourcesDir ?: return
        if (!dir.isDirectory) return
        if (request.preparedAppResources) {
            copyTree(dir, distDir)
        } else {
            CoreGraalvmPackaging.stageAppResourcesLayered(dir, distDir, internalOs, internalArch)
        }
    }

    private fun resolveEffectiveMacExtensions(
        config: PackagingConfig,
        request: GraalvmStageDistributableRequest,
        services: PackagingServices,
    ): List<MacAppExtensionConfig> {
        if (request.macAppExtensions.isNotEmpty()) return request.macAppExtensions
        val configured = config.nativeDistributions.macOS.appExtensions
        val widgets = config.nativeDistributions.macOS.widgets
        if (!widgets.enabled || widgets.definitions.isEmpty() || request.runtimeJarsForWidgets.isEmpty()) {
            return configured
        }
        val appBundleId =
            config.nativeDistributions.macOS.bundleID
                ?: config.mainClass?.substringBeforeLast('.')
                ?: error("macOS widgets need macOS { bundleID } (or a main class in a package)")
        val pkgVersion = request.packageVersion ?: resolveOsPackageVersion(config, TargetOs.MacOS)
        val widgetsDir = request.outputRootDir.resolve(".widgets-staging")
        val widgetsResult =
            MacWidgetsStep.prepare(
                config = config,
                request =
                    MacWidgetsRequest(
                        appBundleId = appBundleId,
                        appVersion = pkgVersion,
                        arch = request.targetArch,
                        runtimeJars = request.runtimeJarsForWidgets,
                        outputDir = widgetsDir,
                        appEntitlementsFile =
                            config.nativeDistributions.macOS.entitlementsFile
                                ?.takeIf { it.isNotBlank() }
                                ?.let(::File),
                    ),
                services = services,
            )
        return configured + widgetsResult.extensionConfig
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun resolveImageName(
    config: PackagingConfig,
    fallback: String,
): String =
    config.graalvm.imageName?.takeIf { it.isNotBlank() }
        ?: config.nativeDistributions.packageName?.takeIf { it.isNotBlank() }
        ?: fallback

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun resolvedOsPackageName(
    config: PackagingConfig,
    fallback: String,
    targetOs: TargetOs,
): String {
    val dist = config.nativeDistributions
    return when (targetOs) {
        TargetOs.MacOS -> dist.macOS.packageName ?: dist.packageName ?: fallback
        TargetOs.Linux -> dist.linux.packageName ?: dist.packageName ?: fallback
        TargetOs.Windows -> dist.windows.packageName ?: dist.packageName ?: fallback
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun resolveOsPackageVersion(
    config: PackagingConfig,
    targetOs: TargetOs,
): String {
    val dist = config.nativeDistributions
    return when (targetOs) {
        TargetOs.MacOS -> dist.macOS.packageVersion ?: dist.packageVersion
        TargetOs.Windows -> dist.windows.packageVersion ?: dist.packageVersion
        TargetOs.Linux -> dist.linux.packageVersion ?: dist.packageVersion
    }?.takeIf { it.isNotBlank() } ?: "1.0.0"
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun MutableList<String>.appendOptimizationArgs(
    gcfg: GraalvmConfig,
    quickBuild: Boolean,
    isOracle: Boolean,
    logger: NucleusLogger,
) {
    if (quickBuild) {
        add("-Ob")
        logger.lifecycle("Quick build mode (-Ob): fast dev compile, not for distribution")
        return
    }
    gcfg.optimization?.let { opt ->
        if (opt.requiresOracle && !isOracle) {
            logger.warn("Optimization ${opt.flag} requires Oracle GraalVM; falling back to -O2 on Community")
            add("-O2")
        } else {
            add(opt.flag)
        }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun MutableList<String>.appendMemoryAndGcArgs(
    gcfg: GraalvmConfig,
    request: GraalvmCompileArgsRequest,
    isOracle: Boolean,
    graalVersion: String?,
    logger: NucleusLogger,
) {
    val gcResolution =
        resolveNativeImageGc(
            requested = gcfg.garbageCollector,
            isOracleGraalvm = isOracle,
            isLinux = request.targetOs == TargetOs.Linux,
            graalvmVersion = graalVersion,
            graalvmHome = request.graalvmHome.absolutePath,
        )
    gcResolution.warning?.let(logger::warn)
    gcResolution.gc?.let { logger.lifecycle("Garbage collector: ${it.id}") }
    addAll(
        nativeImageGcArgs(
            gc = gcResolution.gc,
            maxHeapSize = gcfg.maxHeapSize?.takeIf { it.isNotBlank() },
            maxHeapSizePercent = gcfg.maxHeapSizePercent,
        ),
    )
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun MutableList<String>.appendOracleAndPgoArgs(
    gcfg: GraalvmConfig,
    request: GraalvmCompileArgsRequest,
    isOracle: Boolean,
    logger: NucleusLogger,
) {
    val mlResolution =
        resolveMlProfileInferenceArgs(
            mlProfileInference = gcfg.mlProfileInference,
            isOracleGraalvm = isOracle,
            graalvmHome = request.graalvmHome.absolutePath,
        )
    mlResolution.warning?.let(logger::warn)
    addAll(mlResolution.args)

    when {
        request.pgoMode == "instrument" -> {
            check(isOracle) {
                "PGO instrumentation requires Oracle GraalVM " +
                    "(--pgo-instrument is not available in GraalVM CE, Liberica NIK or Mandrel). " +
                    "Current toolchain: ${request.graalvmHome.absolutePath}."
            }
            add("--pgo-instrument")
            logger.lifecycle(
                "PGO: building instrumented image — run it to record ${request.pgoProfile?.name ?: "default.iprof"}",
            )
        }
        request.quickBuild -> {
            logger.lifecycle("Quick build: skipping PGO profile (dev run)")
        }
        request.pgoMode != "off" && gcfg.pgo.enabled && request.pgoProfile != null && request.pgoProfile.isFile -> {
            if (isOracle) {
                add("--pgo=${request.pgoProfile.absolutePath}")
                logger.lifecycle("PGO: applying recorded profile ${request.pgoProfile}")
            } else {
                logger.warn(
                    "PGO: recorded profile ${request.pgoProfile} ignored — --pgo requires " +
                        "Oracle GraalVM (current toolchain: ${request.graalvmHome.absolutePath})",
                )
            }
        }
    }

    if (request.quickBuild && gcfg.advancedObfuscation) {
        logger.lifecycle("Quick build: skipping advanced obfuscation (dev run)")
    }
    if (gcfg.advancedObfuscation && !request.quickBuild) {
        if (isOracle) {
            add("-H:+UnlockExperimentalVMOptions")
            add("-H:AdvancedObfuscation=")
            add("--enable-sbom=export")
            logger.lifecycle("Advanced obfuscation: enabled (symbols obfuscated; SBOM exported, not embedded)")
        } else {
            logger.warn(
                "Advanced obfuscation ignored — -H:AdvancedObfuscation requires Oracle " +
                    "GraalVM (current toolchain: ${request.graalvmHome.absolutePath})",
            )
        }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun MutableList<String>.appendExactReachabilityArgs(
    gcfg: GraalvmConfig,
    mainClass: String?,
    request: GraalvmCompileArgsRequest,
    logger: NucleusLogger,
) {
    val resolution =
        resolveExactReachabilityMetadata(
            setting = toExactSetting(gcfg),
            mainClassName = mainClass,
            quickBuild = request.quickBuild,
            javaHome = request.graalvmHome,
            reportingMode = MissingRegistrationReportingMode.parse(request.missingRegistrationMode),
        )
    resolution.warning?.let(logger::warn)
    resolution.lifecycleMessage?.let(logger::lifecycle)
    addAll(resolution.buildArgs)
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun toExactSetting(gcfg: GraalvmConfig): ExactReachabilityMetadata =
    when (gcfg.exactReachabilityMetadata) {
        ExactReachabilityMetadata.Kind.OFF -> ExactReachabilityMetadata.OFF
        ExactReachabilityMetadata.Kind.APP_PACKAGES -> ExactReachabilityMetadata.APP_PACKAGES
        ExactReachabilityMetadata.Kind.PACKAGES ->
            ExactReachabilityMetadata.packages(gcfg.exactReachabilityPackages)
    }
