package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.FlathubScreenshot
import dev.nucleusframework.desktop.application.internal.FlathubMimeType
import dev.nucleusframework.desktop.application.internal.FlathubSpec
import dev.nucleusframework.desktop.application.internal.NucleusBundledResources
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderPackaging
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.files.sanitizeFileName
import dev.nucleusframework.internal.utils.OS
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Shared internal resolver mapping [DistributionsConfig] to [FlathubSpec] and Linux PNG icon bytes.
 * Used by both [InstallerStep] (for `tar.gz` metadata injection) and Flathub repository generation.
 */
@OptIn(ExperimentalNucleusPackagingApi::class)
internal object FlathubSpecResolver {
    fun resolveSpec(
        dist: DistributionsConfig,
        executableName: String,
        releaseVersionOverride: String? = null,
        releaseDateOverride: String? = null,
    ): FlathubSpec? {
        val fh = dist.linux.flathub
        if (!fh.enabled) return null
        val fallbackName = sanitizeFileName(dist.packageName ?: executableName)
        val appId =
            checkNotNull(
                CoreElectronBuilderPackaging.resolveAppId(
                    targetOS = OS.Linux,
                    linuxAppId = fh.appId?.takeIf { it.isNotBlank() } ?: dist.linux.flatpak.appId,
                    fallbackPackageName = fallbackName,
                ),
            ) { "Could not resolve Flathub appId from '$fallbackName'" }
        val effectiveVersion =
            dist.linux.packageVersion?.takeIf { it.isNotBlank() }
                ?: dist.packageVersion?.takeIf { it.isNotBlank() }
                ?: "1.0.0"
        val version =
            releaseVersionOverride?.takeIf { it.isNotBlank() }
                ?: fh.version?.takeIf { it.isNotBlank() }
                ?: effectiveVersion
        val releaseDate =
            releaseDateOverride?.takeIf { it.isNotBlank() }
                ?: fh.releaseDate?.takeIf { it.isNotBlank() }
                ?: LocalDate.now(ZoneOffset.UTC).toString()
        val categories =
            fh.categories.ifEmpty {
                (dist.linux.appCategory?.takeIf { it.isNotBlank() } ?: dist.linux.menuGroup)
                    ?.split(';')
                    ?.map(String::trim)
                    ?.filter(String::isNotEmpty)
                    .orEmpty()
            }
        val mimes =
            (dist.fileAssociations + dist.linux.fileAssociations)
                .distinctBy { "${it.extension}:${it.mimeType}" }
                .map { FlathubMimeType(it.mimeType, it.extension, it.description.ifBlank { it.extension }) }
        val schemes = (dist.urlProtocols + dist.linux.urlProtocols).flatMap { it.schemes }.distinct()
        val devName = fh.developerName?.takeIf { it.isNotBlank() } ?: dist.vendor.orEmpty()
        val devId = fh.developerId?.takeIf { it.isNotBlank() } ?: appId.substringBeforeLast('.')
        val resolvedExecutable = fh.executable?.takeIf { it.isNotBlank() } ?: executableName

        return FlathubSpec(
            appId = appId,
            name = dist.appName?.takeIf { it.isNotBlank() } ?: dist.packageName ?: executableName,
            version = version,
            archiveVersion = effectiveVersion,
            releaseDate = releaseDate,
            runtime = fh.runtime,
            runtimeVersion = fh.runtimeVersion,
            sdk = fh.sdk,
            finishArgs = fh.finishArgs,
            executable = resolvedExecutable,
            summary = fh.summary.orEmpty(),
            description = fh.description?.takeIf { it.isNotBlank() } ?: dist.description.orEmpty(),
            projectLicense = fh.projectLicense.orEmpty(),
            developerId = devId,
            developerName = devName,
            homepage = fh.homepage?.takeIf { it.isNotBlank() } ?: dist.homepage,
            bugtrackerUrl = fh.bugtrackerUrl,
            vcsBrowserUrl = fh.vcsBrowserUrl,
            categories = categories,
            keywords = fh.keywords,
            brandingLight = fh.brandingLight,
            brandingDark = fh.brandingDark,
            screenshots = fh.screenshots.map { FlathubScreenshot(it.url, it.caption) },
            mimeTypes = mimes,
            urlSchemes = schemes,
            arches = fh.arches.sortedBy { it.ordinal },
        )
    }

    fun resolveLinuxIconBytes(
        dist: DistributionsConfig,
        projectDir: File?,
    ): ByteArray {
        val configured =
            dist.linux.iconFile?.let { path ->
                if (projectDir != null) resolvePath(projectDir, path) else File(path)
            }
        return if (configured != null && configured.isFile) {
            configured.readBytes()
        } else {
            NucleusBundledResources.readBytes(NucleusBundledResources.DEFAULT_ICON_LINUX)
        }
    }

    fun resolveFlathubIconBytes(
        dist: DistributionsConfig,
        projectDir: File?,
    ): ByteArray {
        val flathubIcon =
            dist.linux.flathub.iconFile?.let { path ->
                if (projectDir != null) resolvePath(projectDir, path) else File(path)
            }
        return if (flathubIcon != null && flathubIcon.isFile) {
            flathubIcon.readBytes()
        } else {
            resolveLinuxIconBytes(dist, projectDir)
        }
    }
}
