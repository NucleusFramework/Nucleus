package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.ConfigLoader
import dev.nucleusframework.cli.config.LoadedConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.pipeline.graalvm.GraalvmBuildEngine
import dev.nucleusframework.cli.pipeline.graalvm.GraalvmBuildRequest
import dev.nucleusframework.cli.pipeline.graalvm.GraalvmBuildResult
import dev.nucleusframework.cli.pipeline.graalvm.GraalvmCompileOptions
import dev.nucleusframework.cli.pipeline.graalvm.GraalvmMetadataBundle
import dev.nucleusframework.cli.pipeline.graalvm.GraalvmMetadataEngine
import dev.nucleusframework.cli.pipeline.graalvm.GraalvmPgoRequest
import dev.nucleusframework.cli.toolchains.JdkInfo
import dev.nucleusframework.cli.toolchains.JdkProvisioner
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.UpdateYmlPublish
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.packaging.AppPropertiesRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingServices
import java.io.File

/** Output of [PipelineOrchestrator.prepareJars]. */
data class PreparedJarsResult(
    val inputs: ResolvedInputs,
    val jars: List<File>,
    val mainJar: File,
    val metadataJar: File,
    val sandboxNativesDir: File?,
)

/**
 * Coordinates end-to-end Nucleus packaging workflows across both the JVM (`jlink` + `jpackage` +
 * AOT + `electron-builder`) and GraalVM Native Image pipelines.
 */
internal class PipelineOrchestrator(
    private val logger: CliLogger,
    private val runner: ProcessRunner,
) {
    private val services: PackagingServices = CoreBridge.asPackagingServices(logger, runner)

    /** Resolves and validates the packaging JDK for [loaded]. */
    fun resolveJdk(loaded: LoadedConfig): Pair<File, JdkInfo> {
        val app = loaded.config.application
        val opt = ConfigLoader.resolveOptimizations(app)
        val javaHome = JdkProvisioner.resolveJavaHome(app.javaHome, opt.lastJdk, logger, runner)
        val info = RuntimeImageEngine.checkRuntime(javaHome, logger, runner)
        return javaHome to info
    }

    /** Generates `nucleus/nucleus-app.properties` and `nucleus-app-metadata.jar`. */
    fun generateAppProperties(loaded: LoadedConfig): File {
        val inputs = BuildInputResolver.resolve(loaded, logger, runner, requireJars = false)
        val outDir = inputs.outputDir.resolve("app-properties")
        val jar =
            requireNotNull(
                NucleusPackaging
                    .generateAppProperties(
                        config = loaded.config.application,
                        request =
                            AppPropertiesRequest(
                                fallbackAppName = inputs.packageName,
                                mainClass = inputs.mainClass.takeIf { it.isNotBlank() },
                                createMetadataJar = true,
                            ),
                        outputDir = outDir,
                        services = services,
                    ).metadataJar,
            )
        logger.lifecycle("Generated ${jar.absolutePath}")
        return jar
    }

    /**
     * Runs the full JAR preparation pipeline: build input discovery, `nucleus-app-metadata.jar`
     * injection, Compose bytecode transforms (`LcdTextDefault`, `LayerDamage`), foreign native lib
     * cleanup, optional sandbox JAR rewriting + shim injection, optional ProGuard, and optional
     * `singleJar` flattening.
     */
    fun prepareJars(
        loaded: LoadedConfig,
        release: Boolean,
        sandboxed: Boolean,
    ): PreparedJarsResult {
        val cfg = loaded.config
        val dist = cfg.application.nativeDistributions
        val inputs = BuildInputResolver.resolve(loaded, logger, runner, requireJars = true)
        val stageDir = cleanDir(inputs.workDir.resolve(if (sandboxed) "jars-sandbox" else "jars"))

        val metadataJar =
            requireNotNull(
                NucleusPackaging
                    .generateAppProperties(
                        config = cfg.application,
                        request =
                            AppPropertiesRequest(
                                fallbackAppName = inputs.packageName,
                                mainClass = inputs.mainClass.takeIf { it.isNotBlank() },
                                createMetadataJar = true,
                            ),
                        outputDir = stageDir.resolve("app-properties"),
                        services = services,
                    ).metadataJar,
            )
        var currentJars = inputs.runtimeJars + metadataJar
        var mainJar = inputs.mainJar

        val lcdEnabled = System.getProperty("nucleus.text.lcd.patch") != "false"
        currentJars =
            BytecodeTransformsProcessor.process(
                jars = currentJars,
                outputDir = stageDir.resolve("transformed"),
                enableLcdText = lcdEnabled,
                enablePartialRedraw = inputs.optimizations.partialRedraw,
                logger = logger,
            )

        if (dist.cleanupNativeLibs) {
            currentJars =
                CleanNativeLibsProcessor.process(
                    jars = currentJars,
                    targetOs = currentOS,
                    targetArch = currentArch,
                    outputDir = stageDir.resolve("cleaned-natives"),
                    logger = logger,
                )
        }

        var sandboxNativesDir: File? = null
        if (sandboxed) {
            val sbResult =
                SandboxJarProcessor.process(
                    jars = currentJars,
                    mainJar = mainJar,
                    keepNativeLibsInJar = dist.sandboxing.keepNativeLibsInJar,
                    workDir = stageDir.resolve("sandbox"),
                    logger = logger,
                )
            currentJars = sbResult.rewrittenJars
            mainJar = sbResult.mainJar
            sandboxNativesDir = sbResult.extractedNativesDir
        }

        val pgConfig = cfg.application.buildTypes.release.proguard
        if (release && pgConfig.isEnabled) {
            val (javaHome, _) = resolveJdk(loaded)
            val pgResult =
                ProguardProcessor.process(
                    ProguardRequest(
                        jars = currentJars,
                        mainJar = mainJar,
                        mainClass = inputs.mainClass,
                        config = pgConfig,
                        forceJoinOutputJars = inputs.optimizations.singleJar,
                        javaHome = javaHome,
                        projectDir = loaded.projectDir,
                        workDir = stageDir.resolve("proguard"),
                    ),
                    logger = logger,
                    runner = runner,
                )
            currentJars = pgResult.outputJars
            mainJar = pgResult.mainJar
        }

        if (inputs.optimizations.singleJar && currentJars.size > 1) {
            val flatJar = stageDir.resolve("${inputs.packageName}-single.jar")
            JarFlattener.flatten(currentJars, flatJar, inputs.mainClass, logger)
            currentJars = listOf(flatJar)
            mainJar = flatJar
        }

        logger.lifecycle("Prepared ${currentJars.size} JAR(s) in ${stageDir.absolutePath}")
        return PreparedJarsResult(inputs, currentJars, mainJar, metadataJar, sandboxNativesDir)
    }

    /** Creates a flattened uber JAR from prepared runtime JARs. */
    fun createUberJar(
        loaded: LoadedConfig,
        release: Boolean,
        sandboxed: Boolean = false,
    ): File {
        val prepared = prepareJars(loaded, release = release, sandboxed = sandboxed)
        val uberOut = prepared.inputs.outputDir.resolve("uber-jar/${prepared.inputs.packageName}-uber.jar")
        JarFlattener.flatten(prepared.jars, uberOut, prepared.inputs.mainClass, logger)
        return uberOut
    }

    /** Builds the custom JRE via `jlink`. */
    fun createRuntimeImage(loaded: LoadedConfig): File {
        val (javaHome, jdkInfo) = resolveJdk(loaded)
        val inputs = BuildInputResolver.resolve(loaded, logger, runner, requireJars = false)
        return RuntimeImageEngine.createRuntimeImage(
            javaHome = javaHome,
            jdkInfo = jdkInfo,
            dist = loaded.config.application.nativeDistributions,
            projectDir = loaded.projectDir,
            outputDir = inputs.outputDir,
            logger = logger,
            runner = runner,
        )
    }

    /** Builds the complete `jpackage` app-image (and generates AOT cache when enabled). */
    fun createAppImage(
        loaded: LoadedConfig,
        release: Boolean,
        sandboxed: Boolean,
        generateAot: Boolean = loaded.config.application.nativeDistributions.isAotCacheEnabled,
    ): AppImageResult {
        val (javaHome, jdkInfo) = resolveJdk(loaded)
        val prepared = prepareJars(loaded, release = release, sandboxed = sandboxed)
        val runtimeDir =
            RuntimeImageEngine.createRuntimeImage(
                javaHome = javaHome,
                jdkInfo = jdkInfo,
                dist = loaded.config.application.nativeDistributions,
                projectDir = loaded.projectDir,
                outputDir = prepared.inputs.outputDir,
                logger = logger,
                runner = runner,
            )
        val subDir = if (sandboxed) "app-sandbox" else "app"
        val destRoot = prepared.inputs.outputDir.resolve(subDir)
        val result =
            AppImageEngine.createAppImage(
                AppImageRequest(
                    config = loaded.config,
                    inputs = prepared.inputs,
                    preparedJars = prepared.jars,
                    mainJar = prepared.mainJar,
                    runtimeImageDir = runtimeDir,
                    javaHome = javaHome,
                    projectDir = loaded.projectDir,
                    destRoot = destRoot,
                    sandboxed = sandboxed,
                    sandboxNativesDir = prepared.sandboxNativesDir,
                ),
                logger = logger,
                runner = runner,
            )
        if (generateAot) {
            AotCacheEngine.generate(
                appImage = result,
                aotConfig = loaded.config.application.nativeDistributions.aotCache,
                javaHome = javaHome,
                jdkInfo = jdkInfo,
                logger = logger,
                runner = runner,
            )
        }
        return result
    }

    /** Generates or refreshes `app.aot` on an existing (or freshly built) app-image. */
    fun generateAotCache(
        loaded: LoadedConfig,
        release: Boolean,
    ): File {
        val (javaHome, jdkInfo) = resolveJdk(loaded)
        val appImage = createAppImage(loaded, release = release, sandboxed = false, generateAot = false)
        return AotCacheEngine.generate(
            appImage = appImage,
            aotConfig = loaded.config.application.nativeDistributions.aotCache,
            javaHome = javaHome,
            jdkInfo = jdkInfo,
            logger = logger,
            runner = runner,
        )
    }

    /** Packages all configured (or CLI-overridden) [TargetFormat]s compatible with the current host OS. */
    fun packageDistributions(
        loaded: LoadedConfig,
        release: Boolean,
        publishOverride: PublishMode?,
    ): List<PackagedFormatResult> {
        val dist = loaded.config.application.nativeDistributions
        val requested = dist.targetFormats.ifEmpty { listOf(TargetFormat.RawAppImage) }
        val compatible = requested.filter { it.isCompatibleWithCurrentOS }
        if (compatible.isEmpty()) {
            cliFail(
                "None of the targetFormats (${requested.joinToString { it.id }}) can be built on $currentOS",
            )
        }

        val outputDir = resolvePath(loaded.projectDir, loaded.config.build.outputDir)
        val results = mutableListOf<PackagedFormatResult>()
        val cache = mutableMapOf<Boolean, AppImageResult>()

        fun getAppImage(sandboxed: Boolean): AppImageResult =
            cache.getOrPut(sandboxed) {
                createAppImage(loaded, release = release, sandboxed = sandboxed)
            }

        for (format in compatible) {
            if (format == TargetFormat.RawAppImage) {
                val img = getAppImage(sandboxed = false)
                results += PackagedFormatResult(format, img.appImageRoot, listOf(img.launcherExecutable))
                continue
            }
            val sandboxed = dist.isSandboxed(format)
            val appImg = getAppImage(sandboxed)
            val formatOutDir = outputDir.resolve("packages/${format.outputDirName}")
            results +=
                ElectronBuilderEngine.packageFormat(
                    PackageFormatRequest(
                        config = loaded.config,
                        baseDir = loaded.projectDir,
                        appImageRoot = appImg.appImageRoot,
                        outputDir = formatOutDir,
                        targetFormat = format,
                        publishOverride = publishOverride,
                    ),
                    logger = logger,
                    runner = runner,
                )
        }

        val updateDirs = results.filter { it.format.producesUpdateManifest }.map { it.outputDir }.distinct()
        if (updateDirs.size > 1) {
            val merged = UpdateYmlPublish.discoverAndMerge(updateDirs.filter(File::isDirectory))
            val mergedDir = outputDir.resolve("packages/merged-update-yml").apply { mkdirs() }
            for (m in merged) {
                mergedDir.resolve(m.fileName).writeText(m.content)
                logger.lifecycle("Merged multi-format update manifest: ${mergedDir.resolve(m.fileName).absolutePath}")
            }
        }
        return results
    }

    /** Builds (if needed) and runs the packaged JVM app-image launcher directly. */
    fun runDistributable(
        loaded: LoadedConfig,
        release: Boolean,
        extraArgs: List<String>,
    ) {
        val img = createAppImage(loaded, release = release, sandboxed = false)
        logger.lifecycle("Launching ${img.launcherExecutable.absolutePath}")
        runner.run(
            ProcessSpec(
                executable = img.launcherExecutable,
                args = extraArgs,
                workingDir = img.appDir,
                logMode = LogMode.Always,
            ),
        )
    }

    /** Runs GraalVM 3-level + static ASM reachability metadata analysis. */
    fun graalvmAnalyzeMetadata(loaded: LoadedConfig): GraalvmMetadataBundle {
        val prepared = prepareJars(loaded, release = false, sandboxed = false)
        val gcfg = loaded.config.application.graalvm
        val userMetadataDir = AppIdentityResolver.resolveGraalvmMetadataDir(gcfg, loaded.projectDir)
        val resDirs = AppIdentityResolver.resolveProjectResourceDirs(loaded.config, loaded.projectDir)
        val workDir = prepared.inputs.outputDir.resolve("graalvm/metadata")
        return GraalvmMetadataEngine.prepareAll(
            config = gcfg,
            jars = prepared.jars,
            projectResourceDirs = resDirs,
            userMetadataDir = userMetadataDir,
            workDir = workDir,
            logger = logger,
            mainClass = prepared.inputs.mainClass,
        )
    }

    /** Compiles and stages a GraalVM native executable. */
    fun graalvmBuild(
        loaded: LoadedConfig,
        quickBuild: Boolean = false,
        sandboxedMac: Boolean = false,
    ): GraalvmBuildResult {
        val prepared = prepareJars(loaded, release = false, sandboxed = false)
        val uberJar = prepared.inputs.outputDir.resolve("graalvm/${prepared.inputs.packageName}-uber.jar")
        JarFlattener.flatten(prepared.jars, uberJar, prepared.inputs.mainClass, logger)
        val outDir = prepared.inputs.outputDir.resolve("graalvm")
        val profile =
            loaded.config.application.graalvm.pgo.profile?.let { resolvePath(loaded.projectDir, it) }
                ?: outDir.resolve("default.iprof").takeIf { it.isFile }
        val options =
            GraalvmCompileOptions(
                quickBuild = quickBuild,
                pgoProfile = profile,
                sandboxedMac = sandboxedMac,
            )
        return GraalvmBuildEngine.build(
            GraalvmBuildRequest(
                config = loaded.config,
                baseDir = loaded.projectDir,
                uberJar = uberJar,
                allJars = prepared.jars,
                outputDir = outDir,
                options = options,
            ),
            logger = logger,
            runner = runner,
        )
    }

    /** Builds a GraalVM native executable and packages it into the configured installer formats. */
    fun graalvmPackage(
        loaded: LoadedConfig,
        publishOverride: PublishMode?,
    ): List<PackagedFormatResult> {
        val built = graalvmBuild(loaded, quickBuild = false)
        val dist = loaded.config.application.nativeDistributions
        val formats = dist.targetFormats.filter { it.isCompatibleWithCurrentOS && it != TargetFormat.RawAppImage }
        if (formats.isEmpty()) {
            return listOf(PackagedFormatResult(TargetFormat.RawAppImage, built.distributableDir, listOf(built.binary)))
        }
        val baseOut =
            resolvePath(loaded.projectDir, loaded.config.build.outputDir).resolve("graalvm/packages")
        return formats.map { format ->
            ElectronBuilderEngine.packageFormat(
                PackageFormatRequest(
                    config = loaded.config,
                    baseDir = loaded.projectDir,
                    appImageRoot = built.distributableDir.parentFile,
                    outputDir = baseOut.resolve(format.outputDirName),
                    targetFormat = format,
                    publishOverride = publishOverride,
                ),
                logger = logger,
                runner = runner,
            )
        }
    }

    /** Runs a fast `-Ob` GraalVM native build and launches the resulting binary. */
    fun graalvmRun(
        loaded: LoadedConfig,
        extraArgs: List<String>,
    ) {
        val built = graalvmBuild(loaded, quickBuild = true)
        logger.lifecycle("Launching GraalVM native binary: ${built.binary.absolutePath}")
        runner.run(
            ProcessSpec(
                executable = built.binary,
                args = loaded.config.application.args + extraArgs,
                workingDir = built.distributableDir,
                logMode = LogMode.Always,
            ),
        )
    }

    /** Runs the JVM app under the GraalVM tracing agent to collect reachability metadata. */
    fun graalvmRunAgent(
        loaded: LoadedConfig,
        metadataDirOverride: String?,
        extraArgs: List<String>,
    ) {
        val prepared = prepareJars(loaded, release = false, sandboxed = false)
        val uberJar = prepared.inputs.outputDir.resolve("graalvm/${prepared.inputs.packageName}-agent-uber.jar")
        JarFlattener.flatten(prepared.jars, uberJar, prepared.inputs.mainClass, logger)
        val targetDir =
            AppIdentityResolver.resolveGraalvmTargetMetadataDir(
                gcfg = loaded.config.application.graalvm,
                baseDir = loaded.projectDir,
                override = metadataDirOverride,
            )
        GraalvmBuildEngine.runAgent(loaded.config, uberJar, targetDir, extraArgs, logger, runner)
    }

    /** Runs GraalVM Profile-Guided Optimization (Oracle GraalVM). */
    fun graalvmPgo(
        loaded: LoadedConfig,
        extraArgs: List<String>,
    ): GraalvmBuildResult {
        val prepared = prepareJars(loaded, release = false, sandboxed = false)
        val uberJar = prepared.inputs.outputDir.resolve("graalvm/${prepared.inputs.packageName}-uber.jar")
        JarFlattener.flatten(prepared.jars, uberJar, prepared.inputs.mainClass, logger)
        return GraalvmBuildEngine.runPgo(
            GraalvmPgoRequest(
                config = loaded.config,
                baseDir = loaded.projectDir,
                uberJar = uberJar,
                allJars = prepared.jars,
                outputDir = prepared.inputs.outputDir.resolve("graalvm"),
                extraAppArgs = extraArgs,
            ),
            logger = logger,
            runner = runner,
        )
    }
}
