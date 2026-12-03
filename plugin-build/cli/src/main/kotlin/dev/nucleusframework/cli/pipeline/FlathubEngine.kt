package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.DistributionsConfig
import dev.nucleusframework.cli.config.FlathubArch
import dev.nucleusframework.cli.config.FlathubScreenshotConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.toolchains.HttpDownloader
import net.coobird.thumbnailator.Thumbnails
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.zip.GZIPInputStream
import javax.imageio.ImageIO

private const val MAX_SUMMARY = 35
private const val TAR_BLOCK = 512
private const val TAR_NAME_LEN = 100
private const val TAR_SIZE_OFFSET = 124
private const val TAR_SIZE_LEN = 12
private const val TAR_TYPE_OFFSET = 156
private const val TAR_MAGIC_OFFSET = 257
private const val TAR_MAGIC_LEN = 5
private const val TAR_PREFIX_OFFSET = 345
private const val TAR_PREFIX_LEN = 155
private const val TAR_OCTAL_RADIX = 8
private const val TAR_GNU_LONG_NAME = 'L'.code.toByte()
private val APP_ID_REGEX = Regex("[A-Za-z_][A-Za-z0-9_-]*(\\.[A-Za-z_][A-Za-z0-9_-]*){2,}")
private val COLOR_REGEX = Regex("#[0-9a-fA-F]{6}")
private val PRERELEASE_REGEX = Regex("(alpha|beta|rc|pre(?:view)?|dev(?:el)?)", RegexOption.IGNORE_CASE)
private val PLAIN_YAML = Regex("[A-Za-z0-9_./:=+@-]+")

/** File association mapped for Flathub shared-mime-info XML. */
data class FlathubMimeType(
    val type: String,
    val extension: String,
    val description: String,
)

/** Resolved Flathub specification used for both `tar.gz` metadata injection and repo generation. */
data class FlathubSpec(
    val appId: String,
    val name: String,
    val version: String,
    val archiveVersion: String,
    val releaseDate: String,
    val runtime: String,
    val runtimeVersion: String,
    val sdk: String,
    val finishArgs: List<String>,
    val executable: String,
    val summary: String,
    val description: String,
    val projectLicense: String,
    val developerId: String,
    val developerName: String,
    val homepage: String?,
    val bugtrackerUrl: String?,
    val vcsBrowserUrl: String?,
    val categories: List<String>,
    val keywords: List<String>,
    val brandingLight: String?,
    val brandingDark: String?,
    val screenshots: List<FlathubScreenshotConfig>,
    val mimeTypes: List<FlathubMimeType>,
    val urlSchemes: List<String>,
    val arches: List<FlathubArch>,
) {
    /** Executable command name linked into `/app/bin/<command>`. */
    val command: String get() = executable.substringAfterLast('/')

    /** Manifest filename (`<appId>.yml`). */
    val manifestFile: String get() = "$appId.yml"

    /** Relative paths of Flathub metadata shipped inside the `tar.gz` under `share/`. */
    val metainfoPath: String get() = "share/metainfo/$appId.metainfo.xml"
    val desktopPath: String get() = "share/applications/$appId.desktop"
    val iconPath: String
        get() = "share/icons/hicolor/${FlathubEngine.ICON_SIZE}x${FlathubEngine.ICON_SIZE}/apps/$appId.png"
    val mimePath: String get() = "share/mime/packages/$appId.xml"
}

/** Single architecture archive source in a Flathub manifest. */
internal data class FlathubSource(
    val arch: FlathubArch,
    val location: String,
    val isUrl: Boolean,
    val sha256: String,
)

/**
 * Generates Flathub repository manifests (`<appId>.yml` + optional `flathub.json`) and
 * archive-embedded AppStream/desktop/icon/mime metadata with 100% parity with the Nucleus plugin.
 */
internal object FlathubEngine {
    const val ICON_SIZE = 512

    /** Resolves a [FlathubSpec] from [dist] (or null if `linux.flathub.enabled` is false). */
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
            screenshots = fh.screenshots,
            mimeTypes = mimes,
            urlSchemes = schemes,
            arches = fh.arches,
        )
    }

    /** Returns Flathub review/linter validation problems for [spec], empty when valid. */
    fun validateSpec(spec: FlathubSpec): List<String> =
        buildList {
            if (!APP_ID_REGEX.matches(spec.appId)) {
                add("appId '${spec.appId}' must be reverse DNS with at least three components (com.example.App)")
            }
            if (spec.summary.isBlank()) add("flathub.summary is required")
            if (spec.summary.length > MAX_SUMMARY) add("flathub.summary exceeds $MAX_SUMMARY characters")
            if (spec.summary.endsWith(".")) add("flathub.summary must not end with a period")
            if (spec.description.isBlank()) add("flathub.description (or nativeDistributions.description) is required")
            if (spec.projectLicense.isBlank()) {
                add("flathub.projectLicense is required (SPDX or LicenseRef-proprietary)")
            }
            if (spec.developerName.isBlank()) add("flathub.developerName (or nativeDistributions.vendor) is required")
            if (spec.categories.isEmpty()) add("flathub.categories (or linux.appCategory) is required")
            if (spec.screenshots.isEmpty()) add("flathub.screenshots requires at least one screenshot")
            if (spec.arches.isEmpty()) add("flathub.arches must not be empty")
            if (PRERELEASE_REGEX.containsMatchIn(spec.version)) {
                add("flathub release version '${spec.version}' looks like a pre-release (rejected by Flathub stable)")
            }
            listOfNotNull(spec.brandingLight, spec.brandingDark).filterNot(COLOR_REGEX::matches).forEach {
                add("branding color '$it' must be #rrggbb")
            }
        }

    /** Returns the metadata files to ship inside the Linux `tar.gz` under `share/`. */
    fun archiveFiles(
        spec: FlathubSpec,
        iconPng: ByteArray,
    ): Map<String, ByteArray> =
        buildMap {
            put(spec.desktopPath, renderDesktopEntry(spec).toByteArray())
            put(spec.metainfoPath, metainfoXml(spec).toByteArray())
            put(spec.iconPath, scaleIcon(iconPng))
            renderMimeInfoXml(spec)?.let { put(spec.mimePath, it.toByteArray()) }
        }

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
        val problems = validateSpec(spec)
        if (problems.isNotEmpty()) {
            cliFail("Flathub configuration has validation errors:\n" + problems.joinToString("\n") { "  - $it" })
        }

        val sources = resolveFlathubSources(dist, spec, outputDir, localArchive, logger)

        outputDir.mkdirs()
        for (legacy in listOf("${spec.appId}.desktop", "${spec.appId}.metainfo.xml", "${spec.appId}.png")) {
            outputDir.resolve(legacy).delete()
        }

        val manifestFile = outputDir.resolve(spec.manifestFile)
        manifestFile.writeText(renderManifest(spec, sources))
        logger.lifecycle("Wrote Flathub manifest: ${manifestFile.absolutePath}")

        val flathubJsonFile = outputDir.resolve("flathub.json")
        val jsonText = renderFlathubJson(spec)
        if (jsonText != null) {
            flathubJsonFile.writeText(jsonText)
            logger.lifecycle("Wrote ${flathubJsonFile.name}")
        } else {
            flathubJsonFile.delete()
        }

        return outputDir
    }

    /** Resolves PNG bytes for the Flathub icon from [dist] or the embedded default Linux PNG. */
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

    /** Renders `<appId>.yml`. */
    internal fun renderManifest(
        spec: FlathubSpec,
        sources: List<FlathubSource>,
    ): String =
        buildString {
            val lib = "/app/lib/${spec.command}"
            appendLine("id: ${yaml(spec.appId)}")
            appendLine("runtime: ${yaml(spec.runtime)}")
            appendLine("runtime-version: '${spec.runtimeVersion}'")
            appendLine("sdk: ${yaml(spec.sdk)}")
            appendLine("separate-locales: false")
            appendLine("command: ${yaml(spec.command)}")
            appendLine()
            appendLine("finish-args:")
            spec.finishArgs.forEach { appendLine("  - ${yaml(it)}") }
            appendLine()
            appendLine("modules:")
            appendLine("  - name: ${yaml(spec.command)}")
            appendLine("    buildsystem: simple")
            appendLine("    build-commands:")
            appendLine("      - mkdir -p $lib /app/bin /app/share")
            appendLine("      - cp -a app/. $lib/")
            appendLine("      - ln -s $lib/${spec.executable} /app/bin/${spec.command}")
            appendLine("      - cp -a $lib/share/. /app/share/")
            appendLine("      - rm -r $lib/share")
            appendLine("    sources:")
            for (source in sources) {
                appendLine("      - type: archive")
                appendLine("        ${if (source.isUrl) "url" else "path"}: ${yaml(source.location)}")
                appendLine("        sha256: ${source.sha256}")
                appendLine("        dest: app")
                appendLine("        only-arches: [${source.arch.flatpakArch}]")
            }
        }

    /** Renders `flathub.json` when restricted to a subset of Flathub architectures, or null otherwise. */
    internal fun renderFlathubJson(spec: FlathubSpec): String? {
        if (spec.arches.toSet() == FlathubArch.entries.toSet()) return null
        val arches = spec.arches.joinToString(", ") { "\"${it.flatpakArch}\"" }
        return "{\n  \"only-arches\": [$arches]\n}\n"
    }

    /** Renders AppStream `<appId>.metainfo.xml`. */
    internal fun metainfoXml(spec: FlathubSpec): String =
        buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine("""<component type="desktop-application">""")
            appendLine("  <id>${xml(spec.appId)}</id>")
            appendLine("  <metadata_license>CC0-1.0</metadata_license>")
            appendLine("  <project_license>${xml(spec.projectLicense)}</project_license>")
            appendLine("  <name>${xml(spec.name)}</name>")
            appendLine("  <summary>${xml(spec.summary)}</summary>")
            appendLine("""  <developer id="${xml(spec.developerId)}">""")
            appendLine("    <name>${xml(spec.developerName)}</name>")
            appendLine("  </developer>")
            appendLine("  <description>")
            descriptionParagraphs(spec.description).forEach { appendLine("    $it") }
            appendLine("  </description>")
            appendLine("  <screenshots>")
            spec.screenshots.forEachIndexed { idx, shot ->
                appendLine(if (idx == 0) """    <screenshot type="default">""" else "    <screenshot>")
                shot.caption?.let { appendLine("      <caption>${xml(it)}</caption>") }
                appendLine("      <image>${xml(shot.url)}</image>")
                appendLine("    </screenshot>")
            }
            appendLine("  </screenshots>")
            appendLine("""  <launchable type="desktop-id">${xml(spec.appId)}.desktop</launchable>""")
            appendMetainfoUrlsAndTaxonomy(this, spec)
            appendLine("""  <content_rating type="oars-1.1"/>""")
            appendLine("  <releases>")
            appendLine("""    <release version="${xml(spec.version)}" date="${xml(spec.releaseDate)}"/>""")
            appendLine("  </releases>")
            appendLine("</component>")
        }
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
        val arch = if (OsUtils.currentArch == HostArch.Arm64) FlathubArch.Aarch64 else FlathubArch.X86_64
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
        val url =
            urlTemplate
                .replace("{version}", spec.archiveVersion)
                .replace("{arch}", arch.archiveToken)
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

private fun renderDesktopEntry(spec: FlathubSpec): String =
    buildString {
        appendLine("[Desktop Entry]")
        appendLine("Type=Application")
        appendLine("Name=${spec.name}")
        appendLine("Comment=${spec.summary}")
        appendLine("Exec=${spec.command} %U")
        appendLine("Icon=${spec.appId}")
        appendLine("Terminal=false")
        appendLine("Categories=${spec.categories.joinToString(";", postfix = ";")}")
        if (spec.keywords.isNotEmpty()) appendLine("Keywords=${spec.keywords.joinToString(";", postfix = ";")}")
        val mime = spec.mimeTypes.map { it.type } + spec.urlSchemes.map { "x-scheme-handler/$it" }
        if (mime.isNotEmpty()) appendLine("MimeType=${mime.joinToString(";", postfix = ";")}")
        appendLine("StartupNotify=true")
    }

private fun renderMimeInfoXml(spec: FlathubSpec): String? {
    if (spec.mimeTypes.isEmpty()) return null
    return buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<mime-info xmlns="http://www.freedesktop.org/standards/shared-mime-info">""")
        for (mime in spec.mimeTypes) {
            appendLine("""  <mime-type type="${xml(mime.type)}">""")
            appendLine("""    <comment>${xml(mime.description)}</comment>""")
            appendLine("""    <glob pattern="*.${xml(mime.extension.removePrefix("."))}"/>""")
            appendLine("  </mime-type>")
        }
        appendLine("</mime-info>")
    }
}

private fun appendMetainfoUrlsAndTaxonomy(
    sb: StringBuilder,
    spec: FlathubSpec,
) {
    val urls =
        listOf(
            "homepage" to spec.homepage,
            "bugtracker" to spec.bugtrackerUrl,
            "vcs-browser" to spec.vcsBrowserUrl,
        )
    for ((type, url) in urls) {
        if (!url.isNullOrBlank()) sb.appendLine("""  <url type="$type">${xml(url)}</url>""")
    }
    sb.appendLine("  <categories>")
    spec.categories.forEach { sb.appendLine("    <category>${xml(it)}</category>") }
    sb.appendLine("  </categories>")
    if (spec.keywords.isNotEmpty()) {
        sb.appendLine("  <keywords>")
        spec.keywords.forEach { sb.appendLine("    <keyword>${xml(it)}</keyword>") }
        sb.appendLine("  </keywords>")
    }
    sb.appendLine("  <provides>")
    sb.appendLine("    <binary>${xml(spec.command)}</binary>")
    spec.mimeTypes.forEach { sb.appendLine("    <mediatype>${xml(it.type)}</mediatype>") }
    sb.appendLine("  </provides>")
    sb.appendLine("  <supports><control>pointing</control><control>keyboard</control></supports>")
    if (spec.brandingLight != null || spec.brandingDark != null) {
        sb.appendLine("  <branding>")
        spec.brandingLight?.let {
            sb.appendLine("""    <color type="primary" scheme_preference="light">$it</color>""")
        }
        spec.brandingDark?.let {
            sb.appendLine("""    <color type="primary" scheme_preference="dark">$it</color>""")
        }
        sb.appendLine("  </branding>")
    }
}

private fun inspectAndHashArchive(
    archive: File,
    spec: FlathubSpec,
): String {
    val entries = archive.inputStream().buffered().use { readTarGzEntries(it) }
    val expected =
        buildList {
            add(spec.desktopPath)
            add(spec.metainfoPath)
            add(spec.iconPath)
            if (spec.mimeTypes.isNotEmpty()) add(spec.mimePath)
        }
    val missing = expected.filterNot { it in entries }
    if (missing.isNotEmpty()) {
        cliFail(
            "Archive '${archive.name}' is missing required Flathub metadata under share/: " +
                "${missing.joinToString()}.\n" +
                "Package the tar.gz with linux.flathub.enabled = true first.",
        )
    }
    return FileUtils.sha256Hex(archive)
}

private fun readTarGzEntries(input: InputStream): List<String> {
    val tar = GZIPInputStream(input)
    val names = mutableListOf<String>()
    val header = ByteArray(TAR_BLOCK)
    var longName: String? = null
    while (tar.readNBytes(header, 0, TAR_BLOCK) == TAR_BLOCK && header.any { it != 0.toByte() }) {
        val rawSize = tarField(header, TAR_SIZE_OFFSET, TAR_SIZE_LEN).trim().ifEmpty { "0" }
        val size = rawSize.toLong(radix = TAR_OCTAL_RADIX)
        val padded = (size + TAR_BLOCK - 1) / TAR_BLOCK * TAR_BLOCK
        if (header[TAR_TYPE_OFFSET] == TAR_GNU_LONG_NAME) {
            longName = String(tar.readNBytes(size.toInt()), Charsets.UTF_8).trimEnd('\u0000')
            tar.skipNBytes(padded - size)
        } else {
            val name =
                longName ?: run {
                    val base = tarField(header, 0, TAR_NAME_LEN)
                    val isUstar = tarField(header, TAR_MAGIC_OFFSET, TAR_MAGIC_LEN) == "ustar"
                    val prefix = if (isUstar) tarField(header, TAR_PREFIX_OFFSET, TAR_PREFIX_LEN) else ""
                    if (prefix.isEmpty()) base else "$prefix/$base"
                }
            longName = null
            name.removePrefix("./").substringAfter('/', "").takeIf { it.isNotEmpty() }?.let(names::add)
            tar.skipNBytes(padded)
        }
    }
    input.transferTo(OutputStream.nullOutputStream())
    return names
}

private fun tarField(
    header: ByteArray,
    offset: Int,
    length: Int,
): String {
    val end = (offset until offset + length).firstOrNull { header[it] == 0.toByte() } ?: (offset + length)
    return String(header, offset, end - offset, Charsets.UTF_8)
}

private fun scaleIcon(png: ByteArray): ByteArray {
    val image = ImageIO.read(ByteArrayInputStream(png)) ?: return png
    if (image.width <= FlathubEngine.ICON_SIZE && image.height <= FlathubEngine.ICON_SIZE) return png
    val scaled =
        Thumbnails
            .of(image)
            .forceSize(FlathubEngine.ICON_SIZE, FlathubEngine.ICON_SIZE)
            .imageType(BufferedImage.TYPE_INT_ARGB)
            .asBufferedImage()
    return ByteArrayOutputStream().also { ImageIO.write(scaled, "png", it) }.toByteArray()
}

private fun descriptionParagraphs(description: String): List<String> =
    description
        .trim()
        .split(Regex("\\n\\s*\\n"))
        .map { block -> block.lines().map(String::trim).filter(String::isNotEmpty) }
        .filter { it.isNotEmpty() }
        .flatMap { lines ->
            if (lines.all { it.startsWith("- ") }) {
                listOf("<ul>") + lines.map { "  <li>${xml(it.removePrefix("- ").trim())}</li>" } + "</ul>"
            } else {
                listOf("<p>${xml(lines.joinToString(" "))}</p>")
            }
        }

private fun xml(text: String): String =
    text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

private fun yaml(text: String): String =
    if (PLAIN_YAML.matches(text) && text != "-") {
        text
    } else {
        "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }
