package dev.nucleusframework.cli.pipeline.graalvm

import dev.nucleusframework.cli.config.GraalvmConfig
import dev.nucleusframework.cli.config.NucleusConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.pipeline.AppIdentityResolver
import dev.nucleusframework.cli.toolchains.GraalvmInstallation
import dev.nucleusframework.cli.toolchains.GraalvmProvisioner
import dev.nucleusframework.desktop.application.dsl.ExactReachabilityMetadata
import dev.nucleusframework.desktop.application.dsl.NativeImageMarch
import dev.nucleusframework.desktop.application.internal.CoreArgFile
import dev.nucleusframework.desktop.application.internal.CoreGraalvmPackaging
import dev.nucleusframework.desktop.application.internal.MissingRegistrationReportingMode
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeDir
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeEntries
import dev.nucleusframework.desktop.application.internal.files.nucleusPackagingOnlyEntries
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.files.shipsSkikoBesideExecutable
import dev.nucleusframework.desktop.application.internal.files.skikoEntriesDroppedFromImage
import dev.nucleusframework.desktop.application.internal.files.unpackNucleusNativeLibs
import dev.nucleusframework.desktop.application.internal.nativeImageGcArgs
import dev.nucleusframework.desktop.application.internal.resolveExactReachabilityMetadata
import dev.nucleusframework.desktop.application.internal.resolveMlProfileInferenceArgs
import dev.nucleusframework.desktop.application.internal.resolveNativeImageGc
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.executableExtension
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

/** Options controlling a GraalVM `native-image` compilation run. */
data class GraalvmCompileOptions(
    val quickBuild: Boolean = false,
    val pgoInstrument: Boolean = false,
    val pgoProfile: File? = null,
    val sandboxedMac: Boolean = false,
)

/** Input parameters for [GraalvmBuildEngine.build]. */
internal data class GraalvmBuildRequest(
    val config: NucleusConfig,
    val baseDir: File,
    val uberJar: File,
    val allJars: List<File>,
    val outputDir: File,
    val options: GraalvmCompileOptions,
)

/** Input parameters for [GraalvmBuildEngine.runPgo]. */
internal data class GraalvmPgoRequest(
    val config: NucleusConfig,
    val baseDir: File,
    val uberJar: File,
    val allJars: List<File>,
    val outputDir: File,
    val extraAppArgs: List<String>,
)

/** Result of compiling and staging a GraalVM native executable bundle. */
data class GraalvmBuildResult(
    val binary: File,
    val distributableDir: File,
    val metadata: GraalvmMetadataBundle,
)

/**
 * Full GraalVM Native Image build engine:
 * - Resolves GraalVM toolchain (CE / Oracle, reusing cached toolchains).
 * - Prepares L1 + L2 + L3 + Static ASM + project resource reachability metadata.
 * - Compiles via `native-image @args` with Oracle vs CE feature gating (`-O3`, `--gc=G1`,
 *   `--pgo`, `-H:-MLProfileInference`, `-H:AdvancedObfuscation`), `-march`, heap ceiling,
 *   `--enable-native-access=ALL-UNNAMED`, and `headless` support.
 * - Stages distributable bundle (binary + companion `.so`/`.dll`/`.dylib` + Skiko + Nucleus natives
 *   + `appResources`), applying `patchelf --set-rpath $ORIGIN` and `strip` on Linux when available.
 * - Supports `run-agent`, `run` (`-Ob`), and `pgo` (instrument -> collect -> optimize).
 */
internal object GraalvmBuildEngine {
    /** Compiles a native image from [GraalvmBuildRequest.uberJar] and stages the distributable. */
    fun build(
        request: GraalvmBuildRequest,
        logger: CliLogger,
        runner: ProcessRunner,
    ): GraalvmBuildResult {
        val gcfg = request.config.application.graalvm
        val graal = GraalvmProvisioner.resolve(gcfg.toolchain, logger, runner)
        val edition = if (graal.isOracle) "Oracle" else "Community"
        logger.lifecycle("Using GraalVM at ${graal.home.absolutePath} ($edition ${graal.graalvmVersion.orEmpty()})")

        val userMetadataDir = AppIdentityResolver.resolveGraalvmMetadataDir(gcfg, request.baseDir)
        val projectResourceDirs = AppIdentityResolver.resolveProjectResourceDirs(request.config, request.baseDir)
        val metadata =
            GraalvmMetadataEngine.prepareAll(
                config = gcfg,
                jars = request.allJars,
                projectResourceDirs = projectResourceDirs,
                userMetadataDir = userMetadataDir,
                workDir = request.outputDir.resolve("metadata"),
                logger = logger,
                mainClass = request.config.application.mainClass,
            )

        val packageName = AppIdentityResolver.resolveGraalvmImageName(request.config)
        val compileDir = request.outputDir.resolve("compile").apply { mkdirs() }
        val strippedUberJar = compileDir.resolve("stripped-app.jar")
        val unpackedLibsDir = cleanDir(compileDir.resolve("nucleus-libs"))
        unpackNucleusNativeLibs(
            sourceJar = request.uberJar,
            targetJar = strippedUberJar,
            libsDir = unpackedLibsDir,
            platformDir = nucleusNativeDir(currentOS, currentArch),
            nucleusEntries = request.uberJar.nucleusNativeEntries(),
            droppedEntries = skikoEntriesDroppedFromImage(currentOS, gcfg.headless),
            packagingOnly = request.uberJar.nucleusPackagingOnlyEntries(),
        )
        val rawBinaryPath = compileDir.resolve(packageName)

        val compileReq = request.copy(uberJar = strippedUberJar)
        val args = buildNativeImageArgs(compileReq, graal, rawBinaryPath, metadata, logger)
        val argFile = compileDir.resolve("native-image.args")
        CoreArgFile.writeArgFile(argFile, args)

        logger.lifecycle(
            "Compiling GraalVM native-image '$packageName' " +
                "(headless=${gcfg.headless}, quick=${request.options.quickBuild})...",
        )
        runner.run(
            ProcessSpec(
                executable = graal.nativeImage,
                args = listOf("@${argFile.absolutePath}"),
                workingDir = compileDir,
                environment =
                    mapOf(
                        "GRAALVM_HOME" to graal.home.absolutePath,
                        "JAVA_HOME" to graal.home.absolutePath,
                    ),
                logMode = LogMode.OnlyWhenVerbose,
            ),
        )

        val compiledBinary = compileDir.resolve("$packageName${currentOS.executableExtension}")
        if (!compiledBinary.isFile) {
            cliFail("native-image succeeded but expected binary was not found: ${compiledBinary.absolutePath}")
        }

        val distDir = request.outputDir.resolve("dist/$packageName")
        stageDistributable(
            StageDistributableRequest(
                config = request.config,
                baseDir = request.baseDir,
                graal = graal,
                compiledBinary = compiledBinary,
                rawUberJar = request.uberJar,
                unpackedLibsDir = unpackedLibsDir,
                distDir = distDir,
            ),
            runner,
        )
        val finalBinary = distDir.resolve(compiledBinary.name)
        logger.lifecycle("GraalVM native distributable ready: ${finalBinary.absolutePath}")
        return GraalvmBuildResult(finalBinary, distDir, metadata)
    }

    /** Runs the app under the GraalVM tracing agent to collect reachability metadata into [targetMetadataDir]. */
    fun runAgent(
        config: NucleusConfig,
        uberJar: File,
        targetMetadataDir: File,
        extraAppArgs: List<String>,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val graal = GraalvmProvisioner.resolve(config.application.graalvm.toolchain, logger, runner)
        targetMetadataDir.mkdirs()
        val javaBin = jvmToolPath("java", graal.home)
        val args =
            buildList {
                add("-agentlib:native-image-agent=config-merge-dir=${targetMetadataDir.absolutePath}")
                addAll(config.application.jvmArgs)
                addAll(config.application.graalvm.jvmArgs)
                add("-jar")
                add(uberJar.absolutePath)
                addAll(config.application.args)
                addAll(extraAppArgs)
            }
        logger.lifecycle("Running GraalVM tracing agent -> ${targetMetadataDir.absolutePath}")
        runner.run(ProcessSpec(executable = javaBin, args = args, logMode = LogMode.Always))
    }

    /** Executes the full PGO workflow: instrument -> execute workload -> rebuild with collected `default.iprof`. */
    fun runPgo(
        request: GraalvmPgoRequest,
        logger: CliLogger,
        runner: ProcessRunner,
    ): GraalvmBuildResult {
        val instrumented =
            build(
                GraalvmBuildRequest(
                    config = request.config,
                    baseDir = request.baseDir,
                    uberJar = request.uberJar,
                    allJars = request.allJars,
                    outputDir = request.outputDir.resolve("pgo-instrument"),
                    options = GraalvmCompileOptions(pgoInstrument = true),
                ),
                logger,
                runner,
            )
        val profileFile =
            request.config.application.graalvm.pgo.profile?.let { resolvePath(request.baseDir, it) }
                ?: request.outputDir.resolve("default.iprof")
        profileFile.parentFile?.mkdirs()

        val runArgs =
            listOf("-XX:ProfilesDumpFile=${profileFile.absolutePath}") +
                request.config.application.args +
                request.extraAppArgs
        logger.lifecycle("Running instrumented binary to record PGO profile -> ${profileFile.absolutePath}")
        runner.run(
            ProcessSpec(
                executable = instrumented.binary,
                args = runArgs,
                workingDir = instrumented.distributableDir,
                logMode = LogMode.Always,
            ),
        )
        if (!profileFile.isFile) {
            cliFail("Instrumented binary exited without writing PGO profile at ${profileFile.absolutePath}")
        }
        return build(
            GraalvmBuildRequest(
                config = request.config,
                baseDir = request.baseDir,
                uberJar = request.uberJar,
                allJars = request.allJars,
                outputDir = request.outputDir,
                options = GraalvmCompileOptions(pgoProfile = profileFile),
            ),
            logger,
            runner,
        )
    }

    internal fun buildNativeImageArgs(
        request: GraalvmBuildRequest,
        graal: GraalvmInstallation,
        outputBinary: File,
        metadata: GraalvmMetadataBundle,
        logger: CliLogger,
    ): List<String> {
        val gcfg = request.config.application.graalvm
        val options = request.options
        val march =
            gcfg.march ?: if (currentOS == OS.MacOS && currentArch == Arch.Arm64) {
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

            appendOptimizationArgs(gcfg, graal, options, logger)
            if (gcfg.allCharsets) add("-H:+AddAllCharsets")
            if (gcfg.headless) add("-Djava.awt.headless=true")
            if (options.sandboxedMac) add("-R:-EnableSignalHandling")

            appendMemoryAndGcArgs(gcfg, graal, logger)
            appendOracleAndPgoArgs(gcfg, graal, options, logger)
            appendExactReachabilityArgs(gcfg, request.config.application.mainClass, graal, options, logger)

            if (metadata.configDirs.isNotEmpty()) {
                val joined = metadata.configDirs.joinToString(",") { it.absolutePath }
                add("-H:ConfigurationFileDirectories=$joined")
            }
            addAll(gcfg.buildArgs)
        }
    }
}

private data class StageDistributableRequest(
    val config: NucleusConfig,
    val baseDir: File,
    val graal: GraalvmInstallation,
    val compiledBinary: File,
    val rawUberJar: File,
    val unpackedLibsDir: File,
    val distDir: File,
)

private fun MutableList<String>.appendOptimizationArgs(
    gcfg: GraalvmConfig,
    graal: GraalvmInstallation,
    options: GraalvmCompileOptions,
    logger: CliLogger,
) {
    if (options.quickBuild) {
        add("-Ob")
        return
    }
    gcfg.optimization?.let { opt ->
        if (opt.requiresOracle && !graal.isOracle) {
            logger.warn("Optimization ${opt.flag} requires Oracle GraalVM; falling back to -O2 on Community")
            add("-O2")
        } else {
            add(opt.flag)
        }
    }
}

private fun MutableList<String>.appendMemoryAndGcArgs(
    gcfg: GraalvmConfig,
    graal: GraalvmInstallation,
    logger: CliLogger,
) {
    val gcResolution =
        resolveNativeImageGc(
            requested = gcfg.garbageCollector,
            isOracleGraalvm = graal.isOracle,
            isLinux = currentOS == OS.Linux,
            graalvmVersion = graal.graalvmVersion,
            graalvmHome = graal.home.absolutePath,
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

private fun MutableList<String>.appendOracleAndPgoArgs(
    gcfg: GraalvmConfig,
    graal: GraalvmInstallation,
    options: GraalvmCompileOptions,
    logger: CliLogger,
) {
    val mlResolution =
        resolveMlProfileInferenceArgs(
            mlProfileInference = gcfg.mlProfileInference,
            isOracleGraalvm = graal.isOracle,
            graalvmHome = graal.home.absolutePath,
        )
    mlResolution.warning?.let(logger::warn)
    addAll(mlResolution.args)

    if (gcfg.advancedObfuscation && !options.quickBuild) {
        if (graal.isOracle) {
            add("-H:+UnlockExperimentalVMOptions")
            add("-H:AdvancedObfuscation=")
        } else {
            logger.warn("graalvm.advancedObfuscation requires Oracle GraalVM; skipping on Community")
        }
    }
    if (options.pgoInstrument) {
        if (!graal.isOracle) {
            cliFail("PGO instrumentation (--pgo-instrument) requires Oracle GraalVM")
        }
        add("--pgo-instrument")
    } else if (!options.quickBuild && options.pgoProfile != null && options.pgoProfile.isFile) {
        if (graal.isOracle) {
            add("--pgo=${options.pgoProfile.absolutePath}")
        } else {
            logger.warn("Ignoring PGO profile on non-Oracle GraalVM")
        }
    }
}

private fun MutableList<String>.appendExactReachabilityArgs(
    gcfg: GraalvmConfig,
    mainClass: String?,
    graal: GraalvmInstallation,
    options: GraalvmCompileOptions,
    logger: CliLogger,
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
            quickBuild = options.quickBuild,
            javaHome = graal.home,
            reportingMode = MissingRegistrationReportingMode.WARN,
        )
    resolution.warning?.let(logger::warn)
    resolution.lifecycleMessage?.let(logger::lifecycle)
    addAll(resolution.buildArgs)
}

private fun stageDistributable(
    req: StageDistributableRequest,
    runner: ProcessRunner,
) {
    cleanDir(req.distDir)
    val destBinary = req.distDir.resolve(req.compiledBinary.name)
    req.compiledBinary.copyTo(destBinary, overwrite = true)
    destBinary.setExecutable(true, false)

    if (req.unpackedLibsDir.isDirectory) {
        copyTree(req.unpackedLibsDir, req.distDir)
    }

    AppIdentityResolver.stageLayeredAppResources(
        appResourcesDir = req.config.build.appResourcesDir,
        baseDir = req.baseDir,
        targetDir = req.distDir,
        failIfMissing = false,
    )

    val headless = req.config.application.graalvm.headless
    if (!headless) {
        CoreGraalvmPackaging.copyGuiCompanionLibs(req.graal.home, req.distDir)
    }
    if (shipsSkikoBesideExecutable(currentOS, headless)) {
        CoreGraalvmPackaging.extractSkikoAndIcuForGraalvm(req.rawUberJar, req.distDir)
    }

    if (currentOS == OS.Linux) {
        CoreGraalvmPackaging.patchLinuxBinaryAndLibs(destBinary, req.distDir, CoreBridge.asCoreExec(runner))
    }
}
