package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.FlathubArch
import dev.nucleusframework.desktop.application.dsl.FlathubScreenshot
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.FileAssociationConfig
import dev.nucleusframework.packaging.FlathubConfig
import dev.nucleusframework.packaging.FlathubRepositoryRequest
import dev.nucleusframework.packaging.FlathubScreenshotConfig
import dev.nucleusframework.packaging.LinuxConfig
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.TargetArch
import dev.nucleusframework.packaging.UrlProtocolConfig
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import java.io.Serializable

@Suppress("LongParameterList")
internal data class FlathubRepositoryTaskInput(
    val packageName: String?,
    val appName: String?,
    val packageVersion: String?,
    val description: String?,
    val vendor: String?,
    val homepage: String?,
    val linuxPackageName: String?,
    val linuxPackageVersion: String?,
    val linuxAppCategory: String?,
    val linuxMenuGroup: String?,
    val flathubAppId: String?,
    val runtime: String,
    val runtimeVersion: String,
    val sdk: String,
    val finishArgs: List<String>,
    val executable: String?,
    val summary: String?,
    val flathubDescription: String?,
    val projectLicense: String?,
    val developerId: String?,
    val developerName: String?,
    val bugtrackerUrl: String?,
    val vcsBrowserUrl: String?,
    val categories: List<String>,
    val keywords: List<String>,
    val brandingLight: String?,
    val brandingDark: String?,
    val screenshots: List<FlathubScreenshot>,
    val arches: List<FlathubArch>,
    val mimeTypes: List<FlathubMimeTypeInput>,
    val urlSchemes: List<String>,
    val flathubVersion: String?,
    val fallbackExecutableName: String,
    val releaseVersionOverride: String?,
    val releaseDateOverride: String?,
) : Serializable {
    fun toPackagingConfig(): PackagingConfig =
        PackagingConfig(
            nativeDistributions =
                DistributionsConfig(
                    packageName = packageName,
                    appName = appName,
                    packageVersion = packageVersion,
                    description = description,
                    vendor = vendor,
                    homepage = homepage,
                    linux =
                        LinuxConfig(
                            packageName = linuxPackageName,
                            packageVersion = linuxPackageVersion,
                            appCategory = linuxAppCategory,
                            menuGroup = linuxMenuGroup,
                            flathub =
                                FlathubConfig(
                                    enabled = true,
                                    appId = flathubAppId,
                                    summary = summary,
                                    description = flathubDescription,
                                    projectLicense = projectLicense,
                                    developerId = developerId,
                                    developerName = developerName,
                                    bugtrackerUrl = bugtrackerUrl,
                                    vcsBrowserUrl = vcsBrowserUrl,
                                    categories = categories,
                                    keywords = keywords,
                                    brandingLight = brandingLight,
                                    brandingDark = brandingDark,
                                    screenshots =
                                        screenshots.map { FlathubScreenshotConfig(it.url, it.caption) },
                                    runtime = runtime,
                                    runtimeVersion = runtimeVersion,
                                    sdk = sdk,
                                    finishArgs = finishArgs,
                                    arches = arches,
                                    version = flathubVersion,
                                    executable = executable,
                                ),
                            fileAssociations =
                                mimeTypes.map { mime ->
                                    FileAssociationConfig(
                                        mimeType = mime.type,
                                        extension = mime.extension,
                                        description = mime.description,
                                    )
                                },
                            urlProtocols =
                                if (urlSchemes.isEmpty()) {
                                    emptyList()
                                } else {
                                    listOf(UrlProtocolConfig("flathub", urlSchemes))
                                },
                        ),
                ),
        )

    companion object {
        private const val serialVersionUID: Long = 1L
    }
}

internal fun PackagingConfig.toFlathubTaskInput(
    fallbackPackageName: String,
    fallbackVersion: String,
    fallbackExecutableName: String,
    releaseVersionOverride: String?,
    releaseDateOverride: String?,
): FlathubRepositoryTaskInput {
    val dist = nativeDistributions
    val linux = dist.linux
    val fh = linux.flathub
    return FlathubRepositoryTaskInput(
        packageName = dist.packageName ?: fallbackPackageName,
        appName = dist.appName ?: fallbackPackageName,
        packageVersion = dist.packageVersion ?: fallbackVersion,
        description = dist.description,
        vendor = dist.vendor,
        homepage = dist.homepage,
        linuxPackageName = linux.packageName,
        linuxPackageVersion = linux.packageVersion,
        linuxAppCategory = linux.appCategory,
        linuxMenuGroup = linux.menuGroup,
        flathubAppId = fh.appId,
        runtime = fh.runtime,
        runtimeVersion = fh.runtimeVersion,
        sdk = fh.sdk,
        finishArgs = fh.finishArgs,
        executable = fh.executable,
        summary = fh.summary,
        flathubDescription = fh.description,
        projectLicense = fh.projectLicense,
        developerId = fh.developerId,
        developerName = fh.developerName,
        bugtrackerUrl = fh.bugtrackerUrl,
        vcsBrowserUrl = fh.vcsBrowserUrl,
        categories = fh.categories,
        keywords = fh.keywords,
        brandingLight = fh.brandingLight,
        brandingDark = fh.brandingDark,
        screenshots = fh.screenshots.map { FlathubScreenshot(it.url, it.caption) },
        arches = fh.arches,
        mimeTypes =
            linux.fileAssociations.map { assoc ->
                FlathubMimeTypeInput(assoc.mimeType, assoc.extension, assoc.description)
            },
        urlSchemes = dist.urlProtocols.flatMap { it.schemes }.distinct(),
        flathubVersion = fh.version,
        fallbackExecutableName = fallbackExecutableName,
        releaseVersionOverride = releaseVersionOverride,
        releaseDateOverride = releaseDateOverride,
    )
}

/**
 * Writes the Flathub repository of the app (`linux { flathub { } }`) into [outputDir] via
 * [NucleusPackaging.generateFlathubRepository]: the manifest and, for a subset of architectures,
 * `flathub.json`.
 */
@UntrackedTask(because = "Writes into a directory it does not own, such as a clone of the Flathub repository")
abstract class AbstractGenerateFlathubRepositoryTask : DefaultTask() {
    @get:Input
    internal abstract val flathubInput: Property<FlathubRepositoryTaskInput>

    @get:Input
    @get:Optional
    abstract val archiveUrl: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val localArchive: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Checks the spec, resolves and checks the archives, then writes the repository. */
    @TaskAction
    fun generate() {
        val input = flathubInput.get()
        val hostArch =
            when (System.getProperty("os.arch")) {
                "aarch64", "arm64" -> TargetArch.Arm64
                else -> TargetArch.X64
            }
        try {
            NucleusPackaging.generateFlathubRepository(
                config = input.toPackagingConfig(),
                request =
                    FlathubRepositoryRequest(
                        outputDir = outputDir.get().asFile,
                        fallbackExecutableName = input.fallbackExecutableName,
                        localArchive = localArchive.orNull?.asFile,
                        archiveUrlOverride = archiveUrl.orNull,
                        targetArch = hostArch,
                        releaseVersionOverride = input.releaseVersionOverride,
                        releaseDateOverride = input.releaseDateOverride,
                    ),
                services = logger.asPackagingServices(),
            )
        } catch (e: IllegalStateException) {
            throw GradleException(e.message ?: "Flathub repository generation failed", e)
        }
    }
}

internal data class FlathubMimeTypeInput(
    val type: String,
    val extension: String,
    val description: String,
) : Serializable {
    companion object {
        private const val serialVersionUID: Long = 1L
    }
}
