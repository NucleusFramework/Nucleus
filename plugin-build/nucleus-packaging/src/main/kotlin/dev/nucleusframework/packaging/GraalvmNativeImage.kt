package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.ExactReachabilityMetadata
import dev.nucleusframework.desktop.application.dsl.NativeImageMarch
import dev.nucleusframework.desktop.application.internal.CoreArgFile
import dev.nucleusframework.desktop.application.internal.CoreGraalvmPackaging
import dev.nucleusframework.desktop.application.internal.MissingRegistrationReportingMode
import dev.nucleusframework.desktop.application.internal.analyzer.BytecodeAnalyzer
import dev.nucleusframework.desktop.application.internal.analyzer.buildReachabilityMetadataJson
import dev.nucleusframework.desktop.application.internal.discoverMavenArtifactCoordinates
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeDir
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeEntries
import dev.nucleusframework.desktop.application.internal.files.nucleusPackagingOnlyEntries
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.files.shipsSkikoBesideExecutable
import dev.nucleusframework.desktop.application.internal.files.skikoEntriesDroppedFromImage
import dev.nucleusframework.desktop.application.internal.files.unpackNucleusNativeLibs
import dev.nucleusframework.desktop.application.internal.filterLibraryMetadata
import dev.nucleusframework.desktop.application.internal.generateProjectResourceMetadata
import dev.nucleusframework.desktop.application.internal.nativeImageGcArgs
import dev.nucleusframework.desktop.application.internal.resolveExactReachabilityMetadata
import dev.nucleusframework.desktop.application.internal.resolveMetadataRepositoryFromArtifacts
import dev.nucleusframework.desktop.application.internal.resolveMlProfileInferenceArgs
import dev.nucleusframework.desktop.application.internal.resolveNativeImageGc
import dev.nucleusframework.desktop.application.internal.writePlatformMetadata
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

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
 * staged app resources + Linux `patchelf`/strip).
 */
@ExperimentalNucleusPackagingApi
public data class GraalvmNativeImageRequest(
    /** Flattened uber JAR containing all runtime classes and resources. */
    val uberJar: File,
    /** Original individual runtime classpath JARs (used for L1/L2 metadata discovery). */
    val allJars: List<File>,
    /** Resolved GraalVM installation. */
    val toolchain: GraalvmToolchainInfo,
    /** Output root directory receiving `metadata/`, `compile/`, and `dist/<imageName>/`. */
    val outputDir: File,
    /** Fallback image name when `graalvm.imageName` and `nativeDistributions.packageName` are unset. */
    val fallbackImageName: String,
    /** Optional entry-point class name (defaults to `config.mainClass`). */
    val mainClass: String? = null,
    /** Optional project root directory used to resolve relative paths. */
    val projectDir: File? = null,
    /** Optional project resource directories scanned when `autoIncludeResources` is enabled. */
    val projectResourceDirs: List<File> = emptyList(),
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
    /** Directory receiving merged reachability metadata (`config-merge-dir`). */
    val targetMetadataDir: File,
    /** Additional application CLI arguments appended after `config.args`. */
    val extraAppArgs: List<String> = emptyList(),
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
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object GraalvmMetadataStep {
    private const val DEFAULT_TARGET_JAVA_VERSION = 25

    internal data class StaticAnalysisStats(
        val reflectionTypes: Int,
        val jniTypes: Int,
        val bundles: Int,
    )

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
            filterLibraryMetadata(
                classpathFiles = request.jars,
                targetJavaVersion = gcfg.javaLanguageVersion,
                headless = gcfg.headless,
                outputDir = l1Dir,
                logger = services.logger,
            )
        if (l1Result.includedCount > 0) configDirs += l1Dir

        val l2Dirs = resolveOracleRepo(gcfg, request, services.logger)
        configDirs += l2Dirs

        val l3Dir = request.workDir.resolve("l3-platform")
        writePlatformMetadata(
            platform = request.targetOs.id,
            outputDir = l3Dir,
            mainClass = request.mainClass ?: config.mainClass,
            headless = gcfg.headless,
        )
        if (l3Dir.resolve("reachability-metadata.json").isFile) configDirs += l3Dir

        val staticDir = request.workDir.resolve("static-analysis")
        val staticStats =
            analyzeBytecode(
                jars = request.jars,
                outputDir = staticDir,
                projectClassDirs = request.projectClassDirs,
                detectOrphanProjectClasses = gcfg.detectOrphanProjectClasses,
                reflectionForProjectClasses = gcfg.reflectionForProjectClasses,
                targetJavaVersion = gcfg.javaLanguageVersion,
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

    internal fun analyzeBytecode(
        jars: List<File>,
        outputDir: File,
        projectClassDirs: Collection<File> = emptyList(),
        detectOrphanProjectClasses: Boolean = false,
        reflectionForProjectClasses: Boolean = false,
        targetJavaVersion: Int = DEFAULT_TARGET_JAVA_VERSION,
    ): StaticAnalysisStats {
        outputDir.mkdirs()
        val existing = jars.filter { it.exists() }
        if (existing.isEmpty()) {
            outputDir.resolve("reachability-metadata.json").writeText("{}\n")
            return StaticAnalysisStats(0, 0, 0)
        }
        val result =
            BytecodeAnalyzer.analyzeClasspath(
                files = existing,
                projectClassDirs = projectClassDirs,
                detectOrphanProjectClasses = detectOrphanProjectClasses,
                reflectionForProjectClasses = reflectionForProjectClasses,
                targetJavaVersion = targetJavaVersion,
            )
        outputDir.resolve("reachability-metadata.json").writeText(
            buildReachabilityMetadataJson(result.allReflectionEntries, result.jniEntries, result.resourcePatterns),
        )
        return StaticAnalysisStats(
            reflectionTypes = result.allReflectionEntries.size,
            jniTypes = result.jniEntries.size,
            bundles = result.resourcePatterns.size,
        )
    }

    private fun resolveOracleRepo(
        gcfg: GraalvmConfig,
        request: GraalvmMetadataRequest,
        logger: NucleusLogger,
    ): List<File> {
        if (!gcfg.metadataRepository.enabled) return emptyList()
        val zipFile =
            request.oracleMetadataRepoZip?.takeIf { it.isFile }
                ?: gcfg.metadataRepository.localZip?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
                ?: return emptyList()
        val artifacts = discoverMavenArtifactCoordinates(request.jars)
        if (artifacts.isEmpty()) return emptyList()
        return resolveMetadataRepositoryFromArtifacts(
            zipFile = zipFile,
            version = gcfg.metadataRepository.version,
            excludedModules = emptySet(),
            moduleToConfigVersion = emptyMap(),
            artifacts = artifacts,
            outputDir = request.workDir.resolve("l2-oracle-repo"),
            logger = logger,
        )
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
                        userMetadataDir = request.userMetadataDir,
                        oracleMetadataRepoZip = request.oracleMetadataRepoZip,
                        targetOs = request.targetOs,
                    ),
                services = services,
            )

        val imageName =
            gcfg.imageName?.takeIf { it.isNotBlank() }
                ?: config.nativeDistributions.packageName?.takeIf { it.isNotBlank() }
                ?: request.fallbackImageName
        val compileDir = request.outputDir.resolve("compile").apply { mkdirs() }
        val strippedUberJar = compileDir.resolve("stripped-app.jar")
        val unpackedLibsDir = cleanDir(compileDir.resolve("nucleus-libs"))
        val internalOs = request.targetOs.toInternalOs()
        val internalArch = request.targetArch.toInternalArch()
        unpackNucleusNativeLibs(
            sourceJar = request.uberJar,
            targetJar = strippedUberJar,
            libsDir = unpackedLibsDir,
            platformDir = nucleusNativeDir(internalOs, internalArch),
            nucleusEntries = request.uberJar.nucleusNativeEntries(),
            droppedEntries = skikoEntriesDroppedFromImage(internalOs, gcfg.headless),
            packagingOnly = request.uberJar.nucleusPackagingOnlyEntries(),
        )

        val rawBinaryPath = compileDir.resolve(imageName)
        val args =
            buildNativeImageArgs(
                config = config,
                request = request.copy(uberJar = strippedUberJar),
                outputBinary = rawBinaryPath,
                metadata = metadata,
                logger = services.logger,
            )
        val argFile = compileDir.resolve("native-image.args")
        CoreArgFile.writeArgFile(argFile, args)

        services.logger.lifecycle(
            "Compiling GraalVM native-image '$imageName' (headless=${gcfg.headless}, quick=${request.quickBuild})...",
        )
        val execRes =
            services.processExecutor.exec(
                command = listOf(graal.nativeImage.absolutePath, "@${argFile.absolutePath}"),
                workingDir = compileDir,
                environment =
                    mapOf(
                        "GRAALVM_HOME" to graal.home.absolutePath,
                        "JAVA_HOME" to graal.home.absolutePath,
                    ),
            )
        if (!execRes.succeeded) {
            error("native-image failed with exit code ${execRes.exitCode}:\n${execRes.output.trim()}")
        }

        val exeExt = if (request.targetOs == TargetOs.Windows) ".exe" else ""
        val compiledBinary = compileDir.resolve("$imageName$exeExt")
        check(compiledBinary.isFile) {
            "native-image succeeded but expected binary was not found: ${compiledBinary.absolutePath}"
        }

        val distDir = request.outputDir.resolve("dist/$imageName")
        stageDistributable(config, request, compiledBinary, unpackedLibsDir, distDir, services)
        val finalBinary = distDir.resolve(compiledBinary.name)
        services.logger.lifecycle("GraalVM native distributable ready: ${finalBinary.absolutePath}")
        return GraalvmNativeImageResult(finalBinary, distDir, metadata)
    }

    fun runAgent(
        config: PackagingConfig,
        request: GraalvmAgentRequest,
        services: PackagingServices,
    ) {
        request.targetMetadataDir.mkdirs()
        val javaBin = jvmToolPath("java", request.toolchain.home)
        val args =
            buildList {
                add("-agentlib:native-image-agent=config-merge-dir=${request.targetMetadataDir.absolutePath}")
                addAll(config.jvmArgs)
                addAll(config.graalvm.jvmArgs)
                add("-jar")
                add(request.uberJar.absolutePath)
                addAll(config.args)
                addAll(request.extraAppArgs)
            }
        services.logger.lifecycle("Running GraalVM tracing agent -> ${request.targetMetadataDir.absolutePath}")
        val res = services.processExecutor.exec(listOf(javaBin.absolutePath) + args, null, emptyMap())
        if (!res.succeeded) {
            error("GraalVM tracing agent exited with code ${res.exitCode}:\n${res.output.trim()}")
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
                userMetadataDir = request.userMetadataDir,
                oracleMetadataRepoZip = request.oracleMetadataRepoZip,
                appResourcesDir = request.appResourcesDir,
                pgoInstrument = true,
                targetOs = request.targetOs,
                targetArch = request.targetArch,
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

    internal fun buildNativeImageArgs(
        config: PackagingConfig,
        request: GraalvmNativeImageRequest,
        outputBinary: File,
        metadata: GraalvmMetadataBundle,
        logger: NucleusLogger,
    ): List<String> {
        val gcfg = config.graalvm
        val march =
            gcfg.march ?: if (request.targetOs == TargetOs.MacOS && request.targetArch == TargetArch.Arm64) {
                NativeImageMarch.NATIVE
            } else {
                NativeImageMarch.COMPATIBILITY
            }
        return buildList {
            add("-jar")
            add(request.uberJar.absolutePath)
            add("-o")
            add(outputBinary.absolutePath)
            add("-march=${march.flag}")
            add("--no-fallback")
            add("--enable-native-access=ALL-UNNAMED")

            appendOptimizationArgs(gcfg, request, logger)
            if (gcfg.allCharsets) add("-H:+AddAllCharsets")
            if (gcfg.headless) add("-Djava.awt.headless=true")
            if (request.sandboxedMac) add("-R:-EnableSignalHandling")

            appendMemoryAndGcArgs(gcfg, request, logger)
            appendOracleAndPgoArgs(gcfg, request, logger)
            appendExactReachabilityArgs(gcfg, request.mainClass ?: config.mainClass, request, logger)

            if (metadata.configDirs.isNotEmpty()) {
                add("-H:ConfigurationFileDirectories=${metadata.configDirs.joinToString(",") { it.absolutePath }}")
            }
            addAll(gcfg.buildArgs)
        }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun MutableList<String>.appendOptimizationArgs(
    gcfg: GraalvmConfig,
    request: GraalvmNativeImageRequest,
    logger: NucleusLogger,
) {
    if (request.quickBuild) {
        add("-Ob")
        return
    }
    gcfg.optimization?.let { opt ->
        if (opt.requiresOracle && !request.toolchain.isOracle) {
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
    request: GraalvmNativeImageRequest,
    logger: NucleusLogger,
) {
    val gcResolution =
        resolveNativeImageGc(
            requested = gcfg.garbageCollector,
            isOracleGraalvm = request.toolchain.isOracle,
            isLinux = request.targetOs == TargetOs.Linux,
            graalvmVersion = request.toolchain.version,
            graalvmHome = request.toolchain.home.absolutePath,
        )
    gcResolution.warning?.let(logger::warn)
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
    request: GraalvmNativeImageRequest,
    logger: NucleusLogger,
) {
    val graal = request.toolchain
    val mlResolution =
        resolveMlProfileInferenceArgs(
            mlProfileInference = gcfg.mlProfileInference,
            isOracleGraalvm = graal.isOracle,
            graalvmHome = graal.home.absolutePath,
        )
    mlResolution.warning?.let(logger::warn)
    addAll(mlResolution.args)

    if (gcfg.advancedObfuscation && !request.quickBuild) {
        if (graal.isOracle) {
            add("-H:+UnlockExperimentalVMOptions")
            add("-H:AdvancedObfuscation=")
        } else {
            logger.warn("graalvm.advancedObfuscation requires Oracle GraalVM; skipping on Community")
        }
    }
    if (request.pgoInstrument) {
        check(graal.isOracle) { "PGO instrumentation (--pgo-instrument) requires Oracle GraalVM" }
        add("--pgo-instrument")
    } else if (!request.quickBuild && request.pgoProfile != null && request.pgoProfile.isFile) {
        if (graal.isOracle) {
            add("--pgo=${request.pgoProfile.absolutePath}")
        } else {
            logger.warn("Ignoring PGO profile on non-Oracle GraalVM")
        }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun MutableList<String>.appendExactReachabilityArgs(
    gcfg: GraalvmConfig,
    mainClass: String?,
    request: GraalvmNativeImageRequest,
    logger: NucleusLogger,
) {
    val exactSetting =
        when (gcfg.exactReachabilityMetadata) {
            ExactReachabilityMetadata.Kind.OFF -> ExactReachabilityMetadata.OFF
            ExactReachabilityMetadata.Kind.APP_PACKAGES -> ExactReachabilityMetadata.APP_PACKAGES
            ExactReachabilityMetadata.Kind.PACKAGES ->
                ExactReachabilityMetadata.packages(gcfg.exactReachabilityPackages)
        }
    val resolution =
        resolveExactReachabilityMetadata(
            setting = exactSetting,
            mainClassName = mainClass,
            quickBuild = request.quickBuild,
            javaHome = request.toolchain.home,
            reportingMode = MissingRegistrationReportingMode.WARN,
        )
    resolution.warning?.let(logger::warn)
    resolution.lifecycleMessage?.let(logger::lifecycle)
    addAll(resolution.buildArgs)
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun stageDistributable(
    config: PackagingConfig,
    request: GraalvmNativeImageRequest,
    compiledBinary: File,
    unpackedLibsDir: File,
    distDir: File,
    services: PackagingServices,
) {
    cleanDir(distDir)
    val destBinary = distDir.resolve(compiledBinary.name)
    compiledBinary.copyTo(destBinary, overwrite = true)
    destBinary.setExecutable(true, false)

    if (unpackedLibsDir.isDirectory) {
        copyTree(unpackedLibsDir, distDir)
    }

    if (request.appResourcesDir != null && request.appResourcesDir.isDirectory) {
        AppImageStep.stageAppResources(request.appResourcesDir, distDir, request.targetOs, request.targetArch)
    }

    val headless = config.graalvm.headless
    if (!headless) {
        CoreGraalvmPackaging.copyGuiCompanionLibs(request.toolchain.home, distDir)
    }
    if (shipsSkikoBesideExecutable(request.targetOs.toInternalOs(), headless)) {
        CoreGraalvmPackaging.extractSkikoAndIcuForGraalvm(request.uberJar, distDir)
    }
    if (request.targetOs == TargetOs.Linux) {
        CoreGraalvmPackaging.patchLinuxBinaryAndLibs(destBinary, distDir, services.processExecutor)
    }
}
