package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.DistributionsConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.toolchains.HttpDownloader
import dev.nucleusframework.desktop.application.dsl.FlathubArch
import dev.nucleusframework.desktop.application.dsl.FlathubScreenshot
import dev.nucleusframework.desktop.application.internal.FlathubArchive
import dev.nucleusframework.desktop.application.internal.FlathubChecks
import dev.nucleusframework.desktop.application.internal.FlathubMimeType
import dev.nucleusframework.desktop.application.internal.FlathubRepository
import dev.nucleusframework.desktop.application.internal.FlathubSource
import dev.nucleusframework.desktop.application.internal.FlathubSpec
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * CLI facade over `:core`'s shared [FlathubRepository], [FlathubChecks], and [FlathubArchive].
 */
internal object FlathubEngine {
    const val ICON_SIZE = FlathubRepository.ICON_SIZE

    /** Resolves a `:core` [FlathubSpec] from [dist] (or null if `linux.flathub.enabled` is false). */
    fun resolveSpec(
        dist: DistributionsConfig,
        executableName: String,
    ): FlathubSpec? {
        val fh = dist.linux.flathub
        if (!fh.enabled) return null
        val appId =
            fh.appId?.takeIf { it.isNotBlank() }
                ?: dist.linux.flatpak.appId?.takeIf { it.isNotBlank() }
                ?: "com.app.${FileUtils.sanitizeFileName(dist.packageName ?: executableName)}"
        val version = fh.version?.takeIf { it.isNotBlank() } ?: dist.packageVersion
        val releaseDate = fh.releaseDate?.takeIf { it.isNotBlank() } ?: LocalDate.now(ZoneOffset.UTC).toString()
        val categories =
            fh.categories.ifEmpty {
                listOfNotNull(dist.linux.appCategory.takeIf { it.isNotBlank() })
            }
        val mimes =
            (dist.fileAssociations + dist.linux.fileAssociations)
                .distinctBy { "${it.extension}:${it.mimeType}" }
                .map { FlathubMimeType(it.mimeType, it.extension, it.description.ifBlank { it.extension }) }
        val schemes = (dist.urlProtocols + dist.linux.urlProtocols).flatMap { it.schemes }.distinct()
        val devName = fh.developerName?.takeIf { it.isNotBlank() } ?: dist.vendor.orEmpty()
        val devId = fh.developerId?.takeIf { it.isNotBlank() } ?: appId.substringBeforeLast('.')

        return FlathubSpec(
            appId = appId,
            name = dist.appName?.takeIf { it.isNotBlank() } ?: dist.packageName ?: executableName,
            version = version,
            archiveVersion = dist.packageVersion,
            releaseDate = releaseDate,
            runtime = fh.runtime,
            runtimeVersion = fh.runtimeVersion,
            sdk = fh.sdk,
            finishArgs = fh.finishArgs,
            executable = executableName,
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
            arches = fh.arches.map(CoreBridge::toCoreFlathubArch),
        )
    }

    /** Returns Flathub review/linter validation problems for [spec], empty when valid. */
    fun validateSpec(spec: FlathubSpec): List<String> = FlathubChecks.problems(spec)

    /** Returns the metadata files to ship inside the Linux `tar.gz` under `share/`. */
    fun archiveFiles(
        spec: FlathubSpec,
        iconPng: ByteArray,
    ): Map<String, ByteArray> = FlathubRepository.archiveFiles(spec, iconPng)

    /**
     * Generates the Flathub repository directory (`<appId>.yml` and optional `flathub.json`) from
     * either a local `tar.gz` archive ([localArchive]) or the configured remote `archiveUrl`.
     */
    fun generateRepository(
        dist: DistributionsConfig,
        outputDir: File,
        executableName: String,
        localArchive: File?,
        logger: CliLogger,
    ): File {
        val spec =
            resolveSpec(dist, executableName)
                ?: cliFail("linux.flathub.enabled must be true to generate a Flathub repository")
        val problems = FlathubChecks.problems(spec)
        if (problems.isNotEmpty()) {
            cliFail("Flathub configuration has validation errors:\n" + problems.joinToString("\n") { "  - $it" })
        }

        val sources = resolveFlathubSources(dist, spec, outputDir, localArchive, logger)

        outputDir.mkdirs()
        for (legacy in listOf("${spec.appId}.desktop", "${spec.appId}.metainfo.xml", "${spec.appId}.png")) {
            outputDir.resolve(legacy).delete()
        }

        val manifestFile = outputDir.resolve(spec.manifestFile)
        manifestFile.writeText(FlathubRepository.manifest(spec, sources))
        logger.lifecycle("Wrote Flathub manifest: ${manifestFile.absolutePath}")

        val flathubJsonFile = outputDir.resolve("flathub.json")
        val jsonText = FlathubRepository.flathubJson(spec)
        if (jsonText != null) {
            flathubJsonFile.writeText(jsonText)
            logger.lifecycle("Wrote ${flathubJsonFile.name}")
        } else {
            flathubJsonFile.delete()
        }

        return outputDir
    }

    /** Resolves PNG bytes for Linux packaging/Flathub icon from [dist] or the embedded default PNG. */
    fun resolveIconBytes(
        dist: DistributionsConfig,
        baseDir: File,
    ): ByteArray {
        val configured = dist.linux.iconFile?.let { FileUtils.resolvePath(baseDir, it) }
        return if (configured != null && configured.isFile) {
            configured.readBytes()
        } else {
            EmbeddedResources.readBytes(EmbeddedResources.DEFAULT_ICON_LINUX)
        }
    }

    /** Renders `<appId>.yml` via `:core` [FlathubRepository]. */
    internal fun renderManifest(
        spec: FlathubSpec,
        sources: List<FlathubSource>,
    ): String = FlathubRepository.manifest(spec, sources)

    /** Renders `flathub.json` via `:core` [FlathubRepository]. */
    internal fun renderFlathubJson(spec: FlathubSpec): String? = FlathubRepository.flathubJson(spec)

    /** Renders AppStream `<appId>.metainfo.xml` via `:core` [FlathubRepository]. */
    internal fun metainfoXml(spec: FlathubSpec): String = FlathubRepository.metainfo(spec)
}

private fun resolveFlathubSources(
    dist: DistributionsConfig,
    spec: FlathubSpec,
    outputDir: File,
    localArchive: File?,
    logger: CliLogger,
): List<FlathubSource> {
    if (localArchive != null) {
        if (!localArchive.isFile) {
            cliFail("Local Flathub archive not found: ${localArchive.absolutePath}")
        }
        val arch = if (OsUtils.currentArch == HostArch.Arm64) FlathubArch.AARCH64 else FlathubArch.X86_64
        val sha = inspectAndHashArchive(localArchive, spec)
        val destArchive = outputDir.apply { mkdirs() }.resolve(localArchive.name)
        if (localArchive.canonicalFile != destArchive.canonicalFile) {
            localArchive.copyTo(destArchive, overwrite = true)
        }
        return listOf(FlathubSource(arch = arch, location = localArchive.name, isUrl = false, sha256 = sha))
    }

    val urlTemplate =
        dist.linux.flathub.archiveUrl?.takeIf { it.isNotBlank() }
            ?: cliFail("Set linux.flathub.archiveUrl or pass --local-archive <path-to-tar.gz>")
    return spec.arches.map { arch ->
        val url = FlathubRepository.archiveUrl(urlTemplate, spec.archiveVersion, arch)
        val tmp = File.createTempFile("nucleus-flathub-", ".tar.gz")
        try {
            logger.lifecycle("Downloading Flathub archive for ${arch.flatpakArch}: $url")
            HttpDownloader.downloadFile(url, tmp, logger)
            val sha = inspectAndHashArchive(tmp, spec)
            FlathubSource(arch = arch, location = url, isUrl = true, sha256 = sha)
        } finally {
            tmp.delete()
        }
    }
}

private fun inspectAndHashArchive(
    archive: File,
    spec: FlathubSpec,
): String {
    val entries = archive.inputStream().buffered().use { FlathubArchive.entries(it) }
    val required =
        buildList {
            add(spec.desktopPath)
            add(spec.metainfoPath)
            add(spec.iconPath)
            if (spec.mimeTypes.isNotEmpty()) add(spec.mimePath)
        }
    val missing = required.filterNot { it in entries }
    if (missing.isNotEmpty()) {
        cliFail(
            "Archive ${archive.name} is missing Flathub metadata under share/: ${missing.joinToString()}. " +
                "Build the tar.gz with linux.flathub.enabled = true first.",
        )
    }
    return FileUtils.sha256Hex(archive)
}
