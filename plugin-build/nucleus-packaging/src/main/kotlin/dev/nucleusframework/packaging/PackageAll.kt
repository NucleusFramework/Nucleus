package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import java.io.File

/**
 * Inputs for [NucleusPackaging.packageAll], the high-level end-to-end JVM desktop packaging
 * convenience entry point composing `checkRuntime` -> `prepareJars` -> `createRuntimeImage` ->
 * `createAppImage` -> optional `generateAotCache` -> `packageInstaller` -> optional
 * `mergeUpdateYml` -> optional `notarize`.
 */
@ExperimentalNucleusPackagingApi
public data class PackageAllRequest(
    /** Compiled classpath, main jar, main class, and optional app resources. */
    val inputs: PackagingInputs,
    /** Packaging JDK home directory providing `jlink` and `jpackage`. */
    val javaHome: File,
    /** Root output directory receiving `runtime/`, `app-images/`, and `packages/`. */
    val outputDir: File,
    /** Scratch working directory for intermediate JAR transforms, staging, and configs. */
    val workDir: File,
    /** Fallback application name used when `packageName` / `appName` are unset. */
    val fallbackAppName: String,
    /** Enables release optimizations (e.g. ProGuard when configured). */
    val release: Boolean = false,
    /** Optional project root directory used to resolve relative icon, script, and key paths. */
    val projectDir: File? = null,
    /** Optional ProGuard fat JAR (required only when `release == true` and ProGuard is enabled). */
    val proguardJar: File? = null,
    /** Optional multi-JAR ProGuard runtime classpath (takes precedence over [proguardJar] when non-empty). */
    val proguardClasspath: List<File> = emptyList(),
    /** Path to `node` executable (required when packaging any format other than `RawAppImage`). */
    val nodeExecutable: File? = null,
    /** Path to `npm` executable (required when packaging any format other than `RawAppImage`). */
    val npmExecutable: File? = null,
    /** Persistent cache directory for `electron-builder` (required for installer formats). */
    val electronBuilderCacheDir: File? = null,
    /** Optional publish mode override (defaults to `config.nativeDistributions.publish.publishMode`). */
    val publishMode: PublishMode? = null,
    /** Optional target formats override (defaults to `config.nativeDistributions.targetFormats`). */
    val formats: List<TargetFormat>? = null,
    /** When `true` on macOS, notarizes produced `.dmg`/`.pkg`/`.zip` artifacts. */
    val notarize: Boolean = false,
    /** Target operating system (defaults to current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
    /** Target CPU architecture (defaults to current host architecture). */
    val targetArch: TargetArch = TargetArch.current(),
)

/** Aggregated outputs of [NucleusPackaging.packageAll]. */
@ExperimentalNucleusPackagingApi
public data class PackageAllResult(
    /** Minimized JLink runtime image directory. */
    val runtimeImageDir: File,
    /** Produced app-image bundles (standard and/or sandboxed). */
    val appImages: List<AppImageResult>,
    /** Produced installer/archive results for each packaged format. */
    val installers: List<PackageInstallerResult>,
    /** Merged auto-update manifest files when multiple updatable formats were built. */
    val mergedUpdateManifests: List<File>,
    /** Notarization results when [PackageAllRequest.notarize] was enabled on macOS. */
    val notarized: List<NotarizeResult>,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object PackageAllStep {
    private val NOTARIZABLE_EXTENSIONS = setOf("dmg", "pkg", "zip")

    fun packageAll(
        config: PackagingConfig,
        request: PackageAllRequest,
        services: PackagingServices,
    ): PackageAllResult {
        val dist = config.nativeDistributions
        val requestedFormats =
            (request.formats ?: dist.targetFormats).ifEmpty { listOf(TargetFormat.RawAppImage) }
        val internalOs = request.targetOs.toInternalOs()
        val compatibleFormats = requestedFormats.filter { it.targetOS == internalOs }
        check(compatibleFormats.isNotEmpty()) {
            "None of the targetFormats (${requestedFormats.joinToString { it.id }}) can be built on ${request.targetOs}"
        }

        val runtimeInfo =
            RuntimeImageStep.checkRuntime(
                CheckRuntimeRequest(
                    javaHome = request.javaHome,
                    requirePackagingTools = true,
                    targetOs = request.targetOs,
                ),
                services,
            )

        val stagedResources =
            request.inputs.appResourcesDir?.takeIf { it.isDirectory }?.let { src ->
                AppImageStep.stageAppResources(
                    sourceDir = src,
                    targetDir = request.workDir.resolve("staged-resources"),
                    targetOs = request.targetOs,
                    targetArch = request.targetArch,
                )
            }

        val runtimeDir =
            RuntimeImageStep.createRuntimeImage(
                config = config,
                request =
                    RuntimeImageRequest(
                        javaHome = request.javaHome,
                        outputDir = request.outputDir.resolve("runtime"),
                        jdkFeatureVersion = runtimeInfo.featureVersion,
                        availableModules = runtimeInfo.availableModules,
                        projectDir = request.projectDir ?: request.inputs.projectDir,
                    ),
                services = services,
            )
        val appImageCache = LinkedHashMap<Boolean, AppImageResult>()

        fun getAppImage(sandboxed: Boolean): AppImageResult =
            appImageCache.getOrPut(sandboxed) {
                buildAppImageForMode(
                    config = config,
                    request = request,
                    runtimeDir = runtimeDir,
                    stagedResources = stagedResources,
                    jdkMajorVersion = runtimeInfo.featureVersion,
                    sandboxed = sandboxed,
                    services = services,
                )
            }

        val installers =
            buildInstallers(config, request, compatibleFormats, ::getAppImage, services)
        val mergedManifests = mergeManifestsIfMultiple(config, request, installers, services)
        val notarized = notarizeIfRequested(config, request, installers, services)

        return PackageAllResult(
            runtimeImageDir = runtimeDir,
            appImages = appImageCache.values.toList(),
            installers = installers,
            mergedUpdateManifests = mergedManifests,
            notarized = notarized,
        )
    }

    @Suppress("LongParameterList")
    private fun buildAppImageForMode(
        config: PackagingConfig,
        request: PackageAllRequest,
        runtimeDir: File,
        stagedResources: File?,
        jdkMajorVersion: Int,
        sandboxed: Boolean,
        services: PackagingServices,
    ): AppImageResult {
        val suffix =
            buildString {
                if (request.release) append("-release")
                if (sandboxed) append("-sandboxed")
            }
        val effectiveProjectDir = request.projectDir ?: request.inputs.projectDir
        val proguardFiles =
            request.proguardClasspath.ifEmpty {
                listOfNotNull(request.proguardJar ?: request.inputs.proguardJar)
            }
        val prepared =
            PrepareJarsStep.prepareJars(
                config = config,
                request =
                    PrepareJarsRequest(
                        runtimeJars = request.inputs.runtimeJars,
                        mainJar = request.inputs.mainJar,
                        mainClass = request.inputs.mainClass,
                        workDir = request.workDir.resolve("jars$suffix"),
                        fallbackAppName = request.fallbackAppName,
                        release = request.release,
                        sandboxed = sandboxed,
                        projectDir = effectiveProjectDir,
                        proguardClasspath = proguardFiles,
                        javaHome = request.javaHome,
                        targetOs = request.targetOs,
                        targetArch = request.targetArch,
                    ),
                services = services,
            )
        val appImage =
            AppImageStep.createAppImage(
                config = config,
                request =
                    AppImageRequest(
                        preparedJars = prepared.jars,
                        mainJar = prepared.mainJar,
                        mainClass = request.inputs.mainClass,
                        runtimeImageDir = runtimeDir,
                        javaHome = request.javaHome,
                        outputDir = request.outputDir.resolve("app-images/app$suffix"),
                        workDir = request.workDir.resolve("app-image$suffix"),
                        fallbackAppName = request.fallbackAppName,
                        projectDir = effectiveProjectDir,
                        appResourcesDir = stagedResources,
                        sandboxed = sandboxed,
                        sandboxNativesDir = prepared.sandboxNativesDir,
                        targetOs = request.targetOs,
                        targetArch = request.targetArch,
                    ),
                services = services,
            )
        if (config.nativeDistributions.aotCache.enabled) {
            AotCacheStep.generate(
                config = config,
                request =
                    AotCacheRequest(
                        appDir = appImage.appDir,
                        javaHome = request.javaHome,
                        jdkMajorVersion = jdkMajorVersion,
                        targetOs = request.targetOs,
                    ),
                services = services,
            )
        }
        return appImage
    }

    private fun buildInstallers(
        config: PackagingConfig,
        request: PackageAllRequest,
        formats: List<TargetFormat>,
        getAppImage: (Boolean) -> AppImageResult,
        services: PackagingServices,
    ): List<PackageInstallerResult> {
        val dist = config.nativeDistributions
        return formats.map { format ->
            if (format == TargetFormat.RawAppImage) {
                val img = getAppImage(false)
                PackageInstallerResult(format, img.appImageRoot, listOf(img.launcherExecutable))
            } else {
                val node =
                    requireNotNull(request.nodeExecutable) {
                        "nodeExecutable is required to package format '${format.id}'"
                    }
                val npm =
                    requireNotNull(request.npmExecutable) {
                        "npmExecutable is required to package format '${format.id}'"
                    }
                val cacheDir =
                    requireNotNull(request.electronBuilderCacheDir) {
                        "electronBuilderCacheDir is required to package format '${format.id}'"
                    }
                val appImg = getAppImage(dist.isSandboxed(format))
                InstallerStep.packageInstaller(
                    config = config,
                    request =
                        PackageInstallerRequest(
                            appImageRoot = appImg.appImageRoot,
                            outputDir = request.outputDir.resolve("packages/${format.outputDirName}"),
                            targetFormat = format,
                            nodeExecutable = node,
                            npmExecutable = npm,
                            electronBuilderCacheDir = cacheDir,
                            fallbackPackageName = request.fallbackAppName,
                            projectDir = request.projectDir,
                            publishMode = request.publishMode,
                            targetOs = request.targetOs,
                            targetArch = request.targetArch,
                        ),
                    services = services,
                )
            }
        }
    }

    private fun mergeManifestsIfMultiple(
        config: PackagingConfig,
        request: PackageAllRequest,
        installers: List<PackageInstallerResult>,
        services: PackagingServices,
    ): List<File> {
        val updateDirs = installers.filter { it.format.producesUpdateManifest }.map { it.outputDir }.distinct()
        if (updateDirs.size <= 1) return emptyList()
        return UpdateFeedStep
            .merge(
                config = config,
                request =
                    MergeUpdateYmlRequest(
                        inputDirs = updateDirs,
                        outputDir = request.outputDir.resolve("packages/merged-update-yml"),
                        uploadToS3 = false,
                        failWhenEmpty = false,
                    ),
                services = services,
            ).writtenFiles
    }

    private fun notarizeIfRequested(
        config: PackagingConfig,
        request: PackageAllRequest,
        installers: List<PackageInstallerResult>,
        services: PackagingServices,
    ): List<NotarizeResult> {
        if (!request.notarize || request.targetOs != TargetOs.MacOS) return emptyList()
        return installers
            .flatMap { it.artifacts }
            .filter { it.extension.lowercase() in NOTARIZABLE_EXTENSIONS }
            .map { artifact ->
                NotarizationStep.notarize(
                    config = config,
                    request =
                        NotarizeRequest(
                            packageFile = artifact,
                            projectDir = request.projectDir,
                            targetOs = request.targetOs,
                        ),
                    services = services,
                )
            }
    }
}
