package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.CompressionLevel
import dev.nucleusframework.cli.config.DistributionsConfig
import dev.nucleusframework.cli.config.FileAssociationConfig
import dev.nucleusframework.cli.config.PublishConfig
import dev.nucleusframework.cli.config.TargetFormat
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.OsUtils
import java.io.File

private const val APPIMAGE_TOOLSET_VERSION = "1.0.3"
private const val DEFAULT_ARTIFACT_TEMPLATE = "\${productName}-\${version}-\${arch}.\${ext}"

/** Parameters handed to [ElectronBuilderConfigGenerator.generate]. */
internal data class ElectronBuilderConfigContext(
    val dist: DistributionsConfig,
    val baseDir: File,
    val targetFormat: TargetFormat,
    val targetArch: HostArch = OsUtils.currentArch,
    val executableName: String,
    val macBundleName: String? = null,
    val startupWMClass: String? = null,
    val linuxIconOverride: File? = null,
    val windowsIconOverride: File? = null,
    val linuxAfterInstall: File? = null,
    val linuxAfterRemove: File? = null,
    val nsisInclude: File? = null,
    val appxManifestTemplate: File? = null,
)

/**
 * Generates electron-builder YAML configuration files with full 1-to-1 parity with the Nucleus
 * Gradle plugin across Linux, macOS, and Windows targets.
 */
internal object ElectronBuilderConfigGenerator {
    /** Renders the complete electron-builder YAML configuration for [ctx]. */
    fun generate(ctx: ElectronBuilderConfigContext): String {
        val yaml = StringBuilder()
        val dist = ctx.dist
        val targetOs = ctx.targetFormat.targetOs

        val productName =
            ctx.macBundleName?.takeIf { targetOs == HostOs.MacOS && it.isNotBlank() }
                ?: (if (targetOs == HostOs.Linux) ctx.executableName else null)
                ?: dist.appName
                ?: dist.packageName
                ?: ctx.executableName

        yaml.appendLine("productName: \"${productName.escapeYamlString()}\"")

        val appId =
            when {
                targetOs == HostOs.MacOS && !dist.macOS.bundleID.isNullOrBlank() -> dist.macOS.bundleID
                !dist.linux.flathub.appId.isNullOrBlank() && targetOs == HostOs.Linux -> dist.linux.flathub.appId
                else -> "com.app.${FileUtils.sanitizeFileName(dist.packageName ?: ctx.executableName)}"
            }
        appendYamlIfNotNull(yaml, "appId", appId)
        appendYamlIfNotNull(yaml, "copyright", dist.copyright)
        if (!dist.homepage.isNullOrBlank()) {
            yaml.appendLine("extraMetadata:")
            yaml.appendLine("  homepage: \"${dist.homepage.escapeYamlString()}\"")
        }

        yaml.appendLine("directories:")
        yaml.appendLine("  output: .")

        appendYamlIfNotNull(yaml, "compression", resolveCompression(dist, ctx.targetFormat)?.id)
        yaml.appendLine(
            "artifactName: \"${resolveArtifactName(dist.artifactName, ctx.targetFormat).escapeYamlString()}\"",
        )

        appendFileAssociations(yaml, dist, ctx.targetFormat, ctx.baseDir)
        appendToolsets(yaml, ctx.targetFormat)

        when (targetOs) {
            HostOs.MacOS -> ElectronBuilderMacWinSections.appendMacConfig(yaml, ctx)
            HostOs.Windows -> ElectronBuilderMacWinSections.appendWindowsConfig(yaml, ctx)
            HostOs.Linux -> ElectronBuilderLinuxSections.appendLinuxConfig(yaml, ctx)
        }

        appendProtocols(yaml, dist, targetOs)
        appendPublishConfig(yaml, dist.publish)
        return yaml.toString()
    }
}

private fun resolveCompression(
    dist: DistributionsConfig,
    format: TargetFormat,
): CompressionLevel? =
    when (format) {
        TargetFormat.AppImage -> dist.linux.appImage.compressionLevel ?: dist.compressionLevel
        TargetFormat.Portable -> dist.windows.portable.compressionLevel ?: dist.compressionLevel
        else -> dist.compressionLevel
    }

private fun resolveArtifactName(
    template: String?,
    format: TargetFormat,
): String {
    val base = template?.takeIf { it.isNotBlank() } ?: DEFAULT_ARTIFACT_TEMPLATE
    if (format == TargetFormat.NsisWeb && !base.contains("-web")) {
        return base.replace(".\${ext}", "-web.\${ext}")
    }
    return base
}

private fun appendFileAssociations(
    yaml: StringBuilder,
    dist: DistributionsConfig,
    format: TargetFormat,
    baseDir: File,
) {
    val platformSpecific =
        when (format.targetOs) {
            HostOs.MacOS -> dist.macOS.fileAssociations
            HostOs.Windows -> dist.windows.fileAssociations
            HostOs.Linux -> dist.linux.fileAssociations
        }
    val all = (dist.fileAssociations + platformSpecific).distinctBy { "${it.extension}:${it.mimeType}" }
    if (all.isEmpty()) return

    yaml.appendLine("fileAssociations:")
    for (assoc in all) {
        appendFileAssociation(yaml, assoc, baseDir)
    }
}

private fun appendFileAssociation(
    yaml: StringBuilder,
    assoc: FileAssociationConfig,
    baseDir: File,
) {
    yaml.appendLine("  - ext: \"${assoc.extension.removePrefix(".").escapeYamlString()}\"")
    if (assoc.description.isNotBlank()) {
        yaml.appendLine("    name: \"${assoc.description.escapeYamlString()}\"")
        yaml.appendLine("    description: \"${assoc.description.escapeYamlString()}\"")
    }
    if (assoc.mimeType.isNotBlank()) {
        yaml.appendLine("    mimeType: \"${assoc.mimeType.escapeYamlString()}\"")
    }
    assoc.iconFile?.let { iconPath ->
        val file = FileUtils.resolvePath(baseDir, iconPath)
        appendYamlIfNotNull(yaml, "    icon", file.absolutePath)
    }
}

private fun appendToolsets(
    yaml: StringBuilder,
    format: TargetFormat,
) {
    val toolsets =
        buildList {
            if (OsUtils.currentOs == HostOs.Windows) add("winCodeSign" to "1.0.0")
            if (format == TargetFormat.AppImage) add("appimage" to APPIMAGE_TOOLSET_VERSION)
        }
    if (toolsets.isEmpty()) return
    yaml.appendLine("toolsets:")
    for ((name, version) in toolsets) {
        yaml.appendLine("  $name: \"$version\"")
    }
}

private fun appendProtocols(
    yaml: StringBuilder,
    dist: DistributionsConfig,
    targetOs: HostOs,
) {
    val platformSpecific =
        when (targetOs) {
            HostOs.MacOS -> dist.macOS.urlProtocols
            HostOs.Windows -> dist.windows.urlProtocols
            HostOs.Linux -> dist.linux.urlProtocols
        }
    val protocols = (dist.urlProtocols + platformSpecific).distinctBy { it.name }
    if (protocols.isEmpty()) return

    yaml.appendLine("protocols:")
    for (protocol in protocols) {
        yaml.appendLine("  - name: \"${protocol.name.escapeYamlString()}\"")
        yaml.appendLine("    schemes:")
        protocol.schemes.forEach { yaml.appendLine("      - \"${it.escapeYamlString()}\"") }
    }
}

private fun appendPublishConfig(
    yaml: StringBuilder,
    publish: PublishConfig,
) {
    val github = publish.github
    val s3 = publish.s3
    val generic = publish.generic
    if (!github.enabled && !s3.enabled && !generic.enabled) {
        yaml.appendLine("publish: null")
        return
    }
    yaml.appendLine("publish:")
    if (github.enabled) {
        yaml.appendLine("  - provider: github")
        appendYamlIfNotNull(yaml, "    owner", github.owner)
        appendYamlIfNotNull(yaml, "    repo", github.repo)
        appendYamlIfNotNull(yaml, "    token", github.token)
        yaml.appendLine("    channel: ${github.channel.id}")
        yaml.appendLine("    releaseType: ${github.releaseType.id}")
    }
    if (s3.enabled) {
        yaml.appendLine("  - provider: s3")
        appendYamlIfNotNull(yaml, "    bucket", s3.bucket)
        appendYamlIfNotNull(yaml, "    region", s3.region)
        appendYamlIfNotNull(yaml, "    path", s3.path)
        appendYamlIfNotNull(yaml, "    acl", s3.acl)
        yaml.appendLine("    publishAutoUpdate: false")
    }
    if (generic.enabled) {
        yaml.appendLine("  - provider: generic")
        appendYamlIfNotNull(yaml, "    url", generic.url)
        yaml.appendLine("    channel: ${generic.channel.id}")
    }
}

internal fun appendYamlIfNotNull(
    yaml: StringBuilder,
    key: String,
    value: String?,
) {
    if (!value.isNullOrBlank()) {
        yaml.appendLine("$key: \"${value.escapeYamlString()}\"")
    }
}

internal fun String.escapeYamlString(): String =
    replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
