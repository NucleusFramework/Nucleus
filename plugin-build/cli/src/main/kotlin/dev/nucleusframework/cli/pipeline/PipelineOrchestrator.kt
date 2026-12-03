package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.ConfigLoader
import dev.nucleusframework.cli.config.LoadedConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.toolchains.CachePaths
import dev.nucleusframework.cli.toolchains.GraalvmProvisioner
import dev.nucleusframework.cli.toolchains.HttpDownloader
import dev.nucleusframework.cli.toolchains.JdkProvisioner
import dev.nucleusframework.cli.toolchains.NodeProvisioner
import dev.nucleusframework.cli.toolchains.ProguardProvisioner
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderToolManager
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.packaging.AotCacheRequest
import dev.nucleusframework.packaging.AppImageRequest
import dev.nucleusframework.packaging.AppImageResult
import dev.nucleusframework.packaging.AppPropertiesRequest
import dev.nucleusframework.packaging.CheckRuntimeRequest
import dev.nucleusframework.packaging.FlattenJarsRequest
import dev.nucleusframework.packaging.GraalvmAgentRequest
import dev.nucleusframework.packaging.GraalvmConfig
import dev.nucleusframework.packaging.GraalvmMetadataBundle
import dev.nucleusframework.packaging.GraalvmMetadataRequest
import dev.nucleusframework.packaging.GraalvmNativeImageRequest
import dev.nucleusframework.packaging.GraalvmNativeImageResult
import dev.nucleusframework.packaging.GraalvmPgoRequest
import dev.nucleusframework.packaging.GraalvmToolchainInfo
import dev.nucleusframework.packaging.JdkRuntimeInfo
import dev.nucleusframework.packaging.MergeUpdateYmlRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackageInstallerRequest
import dev.nucleusframework.packaging.PackageInstallerResult
import dev.nucleusframework.packaging.PackagingServices
import dev.nucleusframework.packaging.PrepareJarsRequest
import dev.nucleusframework.packaging.RuntimeImageRequest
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
    fun resolveJdk(loaded: LoadedConfig): Pair<File, JdkRuntimeInfo> {
        val app = loaded.config.application
        val opt = ConfigLoader.resolveOptimizations(app)
        val javaHome = JdkProvisioner.resolveJavaHome(app.javaHome, opt.lastJdk, logger, runner)
        val info =
            NucleusPackaging.checkRuntime(
                request = CheckRuntimeRequest(javaHome = javaHome, checkJdkVendor = false),
                services = services,
            )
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
        val inputs = BuildInputResolver.resolve(loaded, logger, runner, requireJars = true)
        val stageDir = inputs.workDir.resolve(if (sandboxed) "jars-sandbox" else "jars")
        val pgConfig = cfg.application.buildTypes.release.proguard
        val runProguard = release && pgConfig.isEnabled
        val javaHome = if (runProguard) resolveJdk(loaded).first else null
        val proguardClasspath =
            if (runProguard) {
                ProguardProvisioner.resolveClasspath(pgConfig, loaded.projectDir, logger)
            } else {
                emptyList()
            }

        val prepared =
            NucleusPackaging.prepareJars(
                config = cfg.application,
                request =
                    PrepareJarsRequest(
                        runtimeJars = inputs.runtimeJars,
                        mainJar = inputs.mainJar,
                        mainClass = inputs.mainClass,
                        fallbackAppName = inputs.packageName,
                        workDir = stageDir,
                        projectDir = loaded.projectDir,
                        release = release,
                        sandboxed = sandboxed,
                        javaHome = javaHome,
                        proguardClasspath = proguardClasspath,
                        verbose = logger.verbose,
                    ),
                services = services,
            )
        return PreparedJarsResult(
            inputs = inputs,
            jars = prepared.jars,
            mainJar = prepared.mainJar,
            metadataJar = requireNotNull(prepared.metadataJar),
            sandboxNativesDir = prepared.sandboxNativesDir,
        )
    }

    /** Creates a flattened uber JAR from prepared runtime JARs. */
    fun createUberJar(
        loaded: LoadedConfig,
        release: Boolean,
        sandboxed: Boolean = false,
    ): File {
        val prepared = prepareJars(loaded, release = release, sandboxed = sandboxed)
        val uberOut = prepared.inputs.outputDir.resolve("uber-jar/${prepared.inputs.packageName}-uber.jar")
        return NucleusPackaging.flattenJars(
            request =
                FlattenJarsRequest(
                    jars = prepared.jars,
                    outputJar = uberOut,
                    mainClass = prepared.inputs.mainClass,
                ),
            services = services,
        )
    }

    /** Builds the custom JRE via `jlink`. */
    fun createRuntimeImage(loaded: LoadedConfig): File {
        val (javaHome, jdkInfo) = resolveJdk(loaded)
        val inputs = BuildInputResolver.resolve(loaded, logger, runner, requireJars = false)
        return NucleusPackaging.createRuntimeImage(
            config = loaded.config.application,
            request =
                RuntimeImageRequest(
                    javaHome = javaHome,
                    outputDir = inputs.outputDir.resolve("runtime"),
                    jdkFeatureVersion = jdkInfo.featureVersion,
                    availableModules = jdkInfo.availableModules,
                    projectDir = loaded.projectDir,
                ),
            services = services,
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
            NucleusPackaging.createRuntimeImage(
                config = loaded.config.application,
                request =
                    RuntimeImageRequest(
                        javaHome = javaHome,
                        outputDir = prepared.inputs.outputDir.resolve("runtime"),
                        jdkFeatureVersion = jdkInfo.featureVersion,
                        availableModules = jdkInfo.availableModules,
                        projectDir = loaded.projectDir,
                    ),
                services = services,
            )
        val subDir = if (sandboxed) "app-sandbox" else "app"
        val destRoot = prepared.inputs.outputDir.resolve(subDir)
        val workDirName = if (sandboxed) "jpackage-sandbox" else "jpackage"
        val result =
            NucleusPackaging.createAppImage(
                config = loaded.config.application,
                request =
                    AppImageRequest(
                        preparedJars = prepared.jars,
                        mainJar = prepared.mainJar,
                        mainClass = prepared.inputs.mainClass,
                        runtimeImageDir = runtimeDir,
                        javaHome = javaHome,
                        outputDir = destRoot,
                        workDir = prepared.inputs.workDir.resolve(workDirName),
                        fallbackAppName = prepared.inputs.packageName,
                        projectDir = loaded.projectDir,
                        appResourcesDir = prepared.inputs.stagedAppResourcesDir,
                        sandboxed = sandboxed,
                        sandboxNativesDir = prepared.sandboxNativesDir,
                    ),
                services = services,
            )
        if (generateAot) {
            NucleusPackaging.generateAotCache(
                config = loaded.config.application,
                request =
                    AotCacheRequest(
                        appDir = result.appDir,
                        javaHome = javaHome,
                        jdkMajorVersion = jdkInfo.featureVersion,
                    ),
                services = services,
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
        return NucleusPackaging.generateAotCache(
            config = loaded.config.application,
            request =
                AotCacheRequest(
                    appDir = appImage.appDir,
                    javaHome = javaHome,
                    jdkMajorVersion = jdkInfo.featureVersion,
                ),
            services = services,
        )
    }

    /** Packages all configured (or CLI-overridden) [TargetFormat]s compatible with the current host OS. */
    fun packageDistributions(
        loaded: LoadedConfig,
        release: Boolean,
        publishOverride: PublishMode?,
    ): List<PackageInstallerResult> {
        val dist = loaded.config.application.nativeDistributions
        val requested = dist.targetFormats.ifEmpty { listOf(TargetFormat.RawAppImage) }
        val compatible = requested.filter { it.isCompatibleWithCurrentOS }
        if (compatible.isEmpty()) {
            cliFail(
                "None of the targetFormats (${requested.joinToString { it.id }}) can be built on $currentOS",
            )
        }

        val outputDir = resolvePath(loaded.projectDir, loaded.config.build.outputDir)
        val results = mutableListOf<PackageInstallerResult>()
        val cache = mutableMapOf<Boolean, AppImageResult>()

        fun getAppImage(sandboxed: Boolean): AppImageResult =
            cache.getOrPut(sandboxed) {
                createAppImage(loaded, release = release, sandboxed = sandboxed)
            }

        val needsNode = compatible.any { it != TargetFormat.RawAppImage }
        val node = if (needsNode) NodeProvisioner.resolveNode(dist.nodeJs, logger, runner) else null
        val ebCacheDir = CachePaths.electronBuilderDir(ElectronBuilderToolManager.ELECTRON_BUILDER_VERSION)
        val fallbackName = AppIdentityResolver.resolvePackageName(dist)

        for (format in compatible) {
            if (format == TargetFormat.RawAppImage) {
                val img = getAppImage(sandboxed = false)
                results += PackageInstallerResult(format, img.appImageRoot, listOf(img.launcherExecutable))
                continue
            }
            val sandboxed = dist.isSandboxed(format)
            val appImg = getAppImage(sandboxed)
            val formatOutDir = outputDir.resolve("packages/${format.outputDirName}")
            val resolvedNode = checkNotNull(node)
            results +=
                NucleusPackaging.packageInstaller(
                    config = loaded.config.application,
                    request =
                        PackageInstallerRequest(
                            appImageRoot = appImg.appImageRoot,
                            outputDir = formatOutDir,
                            targetFormat = format,
                            nodeExecutable = resolvedNode.node,
                            npmExecutable = resolvedNode.npm,
                            electronBuilderCacheDir = ebCacheDir,
                            fallbackPackageName = fallbackName,
                            projectDir = loaded.projectDir,
                            publishMode = publishOverride,
                        ),
                    services = services,
                )
        }

        val updateDirs = results.filter { it.format.producesUpdateManifest }.map { it.outputDir }.distinct()
        if (updateDirs.size > 1) {
            NucleusPackaging.mergeUpdateYml(
                config = loaded.config.application,
                request =
                    MergeUpdateYmlRequest(
                        inputDirs = updateDirs,
                        outputDir = outputDir.resolve("packages/merged-update-yml"),
                        uploadToS3 = false,
                        failWhenEmpty = false,
                    ),
                services = services,
            )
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
        return NucleusPackaging.prepareGraalvmMetadata(
            config = loaded.config.application,
            request =
                GraalvmMetadataRequest(
                    jars = prepared.jars,
                    workDir = workDir,
                    mainClass = prepared.inputs.mainClass,
                    projectResourceDirs = resDirs,
                    userMetadataDir = userMetadataDir,
                    oracleMetadataRepoZip = resolveOracleRepoZip(gcfg),
                ),
            services = services,
        )
    }

    /** Compiles and stages a GraalVM native executable. */
    fun graalvmBuild(
        loaded: LoadedConfig,
        quickBuild: Boolean = false,
        sandboxedMac: Boolean = false,
    ): GraalvmNativeImageResult {
        val prepared = prepareJars(loaded, release = false, sandboxed = false)
        val uberJar = prepared.inputs.outputDir.resolve("graalvm/${prepared.inputs.packageName}-uber.jar")
        NucleusPackaging.flattenJars(
            FlattenJarsRequest(prepared.jars, uberJar, prepared.inputs.mainClass),
            services,
        )
        val gcfg = loaded.config.application.graalvm
        val outDir = prepared.inputs.outputDir.resolve("graalvm")
        val profile =
            gcfg.pgo.profile?.let { resolvePath(loaded.projectDir, it) }
                ?: outDir.resolve("default.iprof").takeIf { it.isFile }
        return NucleusPackaging.buildGraalvmNativeImage(
            config = loaded.config.application,
            request =
                GraalvmNativeImageRequest(
                    uberJar = uberJar,
                    allJars = prepared.jars,
                    toolchain = resolveGraalvmToolchain(gcfg),
                    outputDir = outDir,
                    fallbackImageName = AppIdentityResolver.resolveGraalvmImageName(loaded.config),
                    mainClass = prepared.inputs.mainClass,
                    projectDir = loaded.projectDir,
                    projectResourceDirs =
                        AppIdentityResolver.resolveProjectResourceDirs(loaded.config, loaded.projectDir),
                    userMetadataDir = AppIdentityResolver.resolveGraalvmMetadataDir(gcfg, loaded.projectDir),
                    oracleMetadataRepoZip = resolveOracleRepoZip(gcfg),
                    appResourcesDir = resolveConfiguredAppResourcesDir(loaded),
                    quickBuild = quickBuild,
                    pgoProfile = profile,
                    sandboxedMac = sandboxedMac,
                ),
            services = services,
        )
    }

    /** Builds a GraalVM native executable and packages it into the configured installer formats. */
    fun graalvmPackage(
        loaded: LoadedConfig,
        publishOverride: PublishMode?,
    ): List<PackageInstallerResult> {
        val built = graalvmBuild(loaded, quickBuild = false)
        val dist = loaded.config.application.nativeDistributions
        val formats = dist.targetFormats.filter { it.isCompatibleWithCurrentOS && it != TargetFormat.RawAppImage }
        if (formats.isEmpty()) {
            return listOf(
                PackageInstallerResult(TargetFormat.RawAppImage, built.distributableDir, listOf(built.binary)),
            )
        }
        val node = NodeProvisioner.resolveNode(dist.nodeJs, logger, runner)
        val ebCacheDir = CachePaths.electronBuilderDir(ElectronBuilderToolManager.ELECTRON_BUILDER_VERSION)
        val fallbackName = AppIdentityResolver.resolvePackageName(dist)
        val baseOut =
            resolvePath(loaded.projectDir, loaded.config.build.outputDir).resolve("graalvm/packages")
        return formats.map { format ->
            NucleusPackaging.packageInstaller(
                config = loaded.config.application,
                request =
                    PackageInstallerRequest(
                        appImageRoot = built.distributableDir.parentFile,
                        outputDir = baseOut.resolve(format.outputDirName),
                        targetFormat = format,
                        nodeExecutable = node.node,
                        npmExecutable = node.npm,
                        electronBuilderCacheDir = ebCacheDir,
                        fallbackPackageName = fallbackName,
                        projectDir = loaded.projectDir,
                        publishMode = publishOverride,
                    ),
                services = services,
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
        NucleusPackaging.flattenJars(
            FlattenJarsRequest(prepared.jars, uberJar, prepared.inputs.mainClass),
            services,
        )
        val gcfg = loaded.config.application.graalvm
        val targetDir =
            AppIdentityResolver.resolveGraalvmTargetMetadataDir(
                gcfg = gcfg,
                baseDir = loaded.projectDir,
                override = metadataDirOverride,
            )
        NucleusPackaging.runGraalvmTracingAgent(
            config = loaded.config.application,
            request =
                GraalvmAgentRequest(
                    uberJar = uberJar,
                    toolchain = resolveGraalvmToolchain(gcfg),
                    targetMetadataDir = targetDir,
                    extraAppArgs = extraArgs,
                ),
            services = services,
        )
    }

    /** Runs GraalVM Profile-Guided Optimization (Oracle GraalVM). */
    fun graalvmPgo(
        loaded: LoadedConfig,
        extraArgs: List<String>,
    ): GraalvmNativeImageResult {
        val prepared = prepareJars(loaded, release = false, sandboxed = false)
        val uberJar = prepared.inputs.outputDir.resolve("graalvm/${prepared.inputs.packageName}-uber.jar")
        NucleusPackaging.flattenJars(
            FlattenJarsRequest(prepared.jars, uberJar, prepared.inputs.mainClass),
            services,
        )
        val gcfg = loaded.config.application.graalvm
        return NucleusPackaging.runGraalvmPgo(
            config = loaded.config.application,
            request =
                GraalvmPgoRequest(
                    uberJar = uberJar,
                    allJars = prepared.jars,
                    toolchain = resolveGraalvmToolchain(gcfg),
                    outputDir = prepared.inputs.outputDir.resolve("graalvm"),
                    fallbackImageName = AppIdentityResolver.resolveGraalvmImageName(loaded.config),
                    mainClass = prepared.inputs.mainClass,
                    projectDir = loaded.projectDir,
                    projectResourceDirs =
                        AppIdentityResolver.resolveProjectResourceDirs(loaded.config, loaded.projectDir),
                    userMetadataDir = AppIdentityResolver.resolveGraalvmMetadataDir(gcfg, loaded.projectDir),
                    oracleMetadataRepoZip = resolveOracleRepoZip(gcfg),
                    appResourcesDir = resolveConfiguredAppResourcesDir(loaded),
                    extraAppArgs = extraArgs,
                ),
            services = services,
        )
    }

    private fun resolveGraalvmToolchain(gcfg: GraalvmConfig): GraalvmToolchainInfo {
        val graal = GraalvmProvisioner.resolve(gcfg.toolchain, logger, runner)
        return GraalvmToolchainInfo(
            home = graal.home,
            nativeImage = graal.nativeImage,
            isOracle = graal.isOracle,
            version = graal.graalvmVersion,
        )
    }

    private fun resolveConfiguredAppResourcesDir(loaded: LoadedConfig): File? =
        loaded.config.build.appResourcesDir
            ?.takeIf { it.isNotBlank() }
            ?.let { resolvePath(loaded.projectDir, it) }
            ?.takeIf { it.isDirectory }

    private fun resolveOracleRepoZip(gcfg: GraalvmConfig): File? {
        val repoCfg = gcfg.metadataRepository
        if (!repoCfg.enabled) return null
        val local = repoCfg.localZip?.takeIf { it.isNotBlank() }?.let(::File)
        if (local != null) return local.takeIf { it.isFile }
        val cached =
            CachePaths
                .metadataRepoDir(repoCfg.version)
                .resolve("graalvm-reachability-metadata-${repoCfg.version}.zip")
        if (!cached.isFile) {
            val url =
                "https://github.com/oracle/graalvm-reachability-metadata/releases/download/" +
                    "${repoCfg.version}/graalvm-reachability-metadata-${repoCfg.version}.zip"
            runCatching {
                logger.lifecycle("Downloading Oracle GraalVM metadata repository v${repoCfg.version}...")
                HttpDownloader.downloadFile(url, cached, logger)
            }.onFailure { err ->
                logger.warn("Could not download Oracle metadata repository (${err.message}); continuing without L2")
                return null
            }
        }
        return cached.takeIf { it.isFile }
    }
}
