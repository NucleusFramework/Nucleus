package dev.nucleusframework.cli.pipeline.graalvm

import dev.nucleusframework.cli.config.GraalvmConfig
import dev.nucleusframework.cli.config.NativeImageMarch
import dev.nucleusframework.cli.config.NucleusConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.pipeline.NucleusNativeUnpacker
import dev.nucleusframework.cli.toolchains.GraalvmInstallation
import dev.nucleusframework.cli.toolchains.GraalvmProvisioner
import java.io.File
import java.util.jar.JarFile

private const val MAX_HEAP_PERCENT = 100

private val LINUX_AWT_LIBS =
    listOf(
        "libawt.so",
        "libawt_xawt.so",
        "libawt_headless.so",
        "libfontmanager.so",
        "libfreetype.so",
        "libjavajpeg.so",
        "libjawt.so",
        "liblcms.so",
        "libmlib_image.so",
        "libsplashscreen.so",
        "libjsig.so",
    )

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

        val userMetadataDir =
            gcfg.metadataDir?.let { FileUtils.resolvePath(request.baseDir, it) }
                ?: request.baseDir.resolve("graalvm").takeIf { it.isDirectory }
        val projectResourceDirs =
            request.config.build.projectResourceDirs.map { FileUtils.resolvePath(request.baseDir, it) }
        val metadata =
            GraalvmMetadataEngine.prepareAll(
                config = gcfg,
                jars = request.allJars,
                projectResourceDirs = projectResourceDirs,
                userMetadataDir = userMetadataDir,
                workDir = request.outputDir.resolve("metadata"),
                logger = logger,
            )

        val packageName = resolveImageName(request.config)
        val compileDir = request.outputDir.resolve("compile").apply { mkdirs() }
        val rawBinaryPath = compileDir.resolve(packageName)

        val args = buildNativeImageArgs(request, graal, rawBinaryPath, metadata, logger)
        val argFile = compileDir.resolve("native-image.args")
        argFile.writeText(args.joinToString("\n", transform = ::escapeArgFileToken) + "\n")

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

        val ext = if (OsUtils.currentOs == HostOs.Windows) ".exe" else ""
        val compiledBinary = compileDir.resolve("$packageName$ext")
        if (!compiledBinary.isFile) {
            cliFail("native-image succeeded but expected binary was not found: ${compiledBinary.absolutePath}")
        }

        val distDir = request.outputDir.resolve("dist/$packageName")
        stageDistributable(
            StageDistributableRequest(request.config, request.baseDir, graal, compiledBinary, request.allJars, distDir),
            logger,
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
        val javaBin = OsUtils.jvmTool(graal.home, "java")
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
            request.config.application.graalvm.pgo.profile?.let { FileUtils.resolvePath(request.baseDir, it) }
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
            gcfg.march ?: if (OsUtils.currentOs == HostOs.MacOS && OsUtils.currentArch == HostArch.Arm64) {
                NativeImageMarch.Native
            } else {
                NativeImageMarch.Compatibility
            }

        return buildList {
            add("-jar")
            add(request.uberJar.absolutePath)
            add("-o")
            add(outputBinary.absolutePath)
            add(march.flag)
            add("--no-fallback")
            add("--enable-native-access=ALL-UNNAMED")

            appendOptimizationArgs(gcfg, graal, options, logger)
            if (gcfg.allCharsets) add("-H:+AddAllCharsets")
            if (gcfg.headless) add("-Djava.awt.headless=true")
            if (options.sandboxedMac) add("-R:-EnableSignalHandling")

            appendMemoryAndGcArgs(gcfg, graal, logger)
            appendOracleAndPgoArgs(gcfg, graal, options, logger)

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
    val allJars: List<File>,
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
    val gc = gcfg.garbageCollector
    if (gc != null) {
        if (gc.requiresOracle && !graal.isOracle) {
            logger.warn("GC ${gc.flag} requires Oracle GraalVM; using default Serial GC")
        } else {
            add(gc.flag)
        }
    }
    if (!gcfg.maxHeapSize.isNullOrBlank()) {
        add("-R:MaxHeapSize=${gcfg.maxHeapSize}")
    } else if (gcfg.maxHeapSizePercent in 1..MAX_HEAP_PERCENT) {
        add("-R:MaximumHeapSizePercent=${gcfg.maxHeapSizePercent}")
    }
}

private fun MutableList<String>.appendOracleAndPgoArgs(
    gcfg: GraalvmConfig,
    graal: GraalvmInstallation,
    options: GraalvmCompileOptions,
    logger: CliLogger,
) {
    if (!gcfg.mlProfileInference && graal.isOracle) {
        add("-H:-MLProfileInference")
    }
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

private fun stageDistributable(
    req: StageDistributableRequest,
    logger: CliLogger,
    runner: ProcessRunner,
) {
    FileUtils.cleanDir(req.distDir)
    val destBinary = req.distDir.resolve(req.compiledBinary.name)
    req.compiledBinary.copyTo(destBinary, overwrite = true)
    destBinary.setExecutable(true, false)

    val dummyMain = req.allJars.firstOrNull() ?: req.compiledBinary
    val scratchJars = req.distDir.resolve(".unpacked-scratch")
    NucleusNativeUnpacker.unpack(
        jars = req.allJars,
        mainJar = dummyMain,
        targetOs = OsUtils.currentOs,
        targetArch = OsUtils.currentArch,
        outJarsDir = scratchJars,
        nativesDir = req.distDir,
        logger = logger,
    )
    FileUtils.deleteRecursivelySafe(scratchJars)

    copyLayeredAppResources(req.config, req.baseDir, req.distDir)
    if (!req.config.application.graalvm.headless) {
        copyGuiCompanionLibs(req.graal, req.allJars, req.distDir)
    }

    if (OsUtils.currentOs == HostOs.Linux) {
        patchLinuxBinaryAndLibs(destBinary, req.distDir, runner)
    }
}

private fun patchLinuxBinaryAndLibs(
    destBinary: File,
    distDir: File,
    runner: ProcessRunner,
) {
    OsUtils.findInPath("patchelf")?.let { patchelf ->
        runner.run(
            ProcessSpec(
                executable = patchelf,
                args = listOf("--set-rpath", "\$ORIGIN", destBinary.absolutePath),
                checkExitCode = false,
                logMode = LogMode.Never,
            ),
        )
        distDir.listFiles { f -> f.isFile && f.name.endsWith(".so") }?.forEach { so ->
            runner.run(
                ProcessSpec(
                    executable = patchelf,
                    args = listOf("--set-rpath", "\$ORIGIN", so.absolutePath),
                    checkExitCode = false,
                    logMode = LogMode.Never,
                ),
            )
        }
    }
    OsUtils.findInPath("strip")?.let { strip ->
        runner.run(
            ProcessSpec(
                executable = strip,
                args = listOf(destBinary.absolutePath),
                checkExitCode = false,
                logMode = LogMode.Never,
            ),
        )
    }
}

private fun copyGuiCompanionLibs(
    graal: GraalvmInstallation,
    allJars: List<File>,
    distDir: File,
) {
    if (OsUtils.currentOs != HostOs.Linux) return
    val libDir = graal.home.resolve("lib")
    for (name in LINUX_AWT_LIBS) {
        val src = libDir.resolve(name)
        if (src.isFile) src.copyTo(distDir.resolve(name), overwrite = true)
    }
    val jvmSo = libDir.resolve("server/libjvm.so")
    if (jvmSo.isFile) jvmSo.copyTo(distDir.resolve("libjvm.so"), overwrite = true)
    for (jar in allJars) {
        if (!jar.isFile || !jar.name.contains("skiko", ignoreCase = true)) continue
        runCatching {
            JarFile(jar).use { jf ->
                for (entry in jf.entries()) {
                    if (!entry.isDirectory && entry.name.endsWith(".so")) {
                        val out = distDir.resolve(entry.name.substringAfterLast('/'))
                        jf.getInputStream(entry).use { inp -> out.outputStream().use { inp.copyTo(it) } }
                    }
                }
            }
        }
    }
}

private fun copyLayeredAppResources(
    config: NucleusConfig,
    baseDir: File,
    distDir: File,
) {
    val rawDir = config.build.appResourcesDir?.takeIf { it.isNotBlank() } ?: return
    val root = FileUtils.resolvePath(baseDir, rawDir)
    if (!root.isDirectory) return
    val resOut = distDir.resolve("resources").apply { mkdirs() }
    val layers =
        listOf(
            root.resolve("common"),
            root.resolve(OsUtils.currentOs.id),
            root.resolve("${OsUtils.currentOs.id}-${OsUtils.currentArch.id}"),
        )
    for (layer in layers) {
        if (layer.isDirectory) FileUtils.copyTree(layer, resOut)
    }
}

private fun resolveImageName(config: NucleusConfig): String =
    config.application.graalvm.imageName?.takeIf { it.isNotBlank() }
        ?: config.application.nativeDistributions.packageName?.takeIf { it.isNotBlank() }
        ?: config.application.nativeDistributions.appName?.let(FileUtils::sanitizeFileName)
        ?: "app"

private fun escapeArgFileToken(arg: String): String {
    val needsQuoting = arg.any { it.isWhitespace() || it == '"' || it == '\\' }
    if (!needsQuoting) return arg
    val escaped = arg.replace("\\", "\\\\").replace("\"", "\\\"")
    return "\"$escaped\""
}
