package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.FlathubArch
import dev.nucleusframework.desktop.application.dsl.FlathubScreenshot
import net.coobird.thumbnailator.Thumbnails
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.Serializable
import java.nio.ByteBuffer
import java.util.zip.GZIPInputStream
import javax.imageio.ImageIO

/** A file type the app opens, from `fileAssociation`. */
public data class FlathubMimeType(
    public val type: String,
    public val extension: String,
    public val description: String,
) : Serializable {
    /** Serialization constants. */
    public companion object {
        private const val serialVersionUID: Long = 1L
    }
}

/** Every value the Flathub repository is written from, resolved from DSL or CLI config. */
public data class FlathubSpec(
    public val appId: String,
    public val name: String,
    /** The release the store shows (metainfo); Flathub's stable remote refuses pre-release words in it. */
    public val version: String,
    /** The package version, the `{version}` of the archive URL. */
    public val archiveVersion: String,
    public val releaseDate: String,
    public val runtime: String,
    public val runtimeVersion: String,
    public val sdk: String,
    public val finishArgs: List<String>,
    /** Path of the executable inside the archive. */
    public val executable: String,
    public val summary: String,
    public val description: String,
    public val projectLicense: String,
    public val developerId: String,
    public val developerName: String,
    public val homepage: String?,
    public val bugtrackerUrl: String?,
    public val vcsBrowserUrl: String?,
    public val categories: List<String>,
    public val keywords: List<String>,
    public val brandingLight: String?,
    public val brandingDark: String?,
    public val screenshots: List<FlathubScreenshot>,
    public val mimeTypes: List<FlathubMimeType>,
    public val urlSchemes: List<String>,
    public val arches: List<FlathubArch>,
) : Serializable {
    /** The command, `/app/bin/<command>`, and the directory under `/app/lib` holding the archive. */
    public val command: String get() = executable.substringAfterLast('/')

    /** The manifest, the only file of the Flathub repository besides `flathub.json`. */
    public val manifestFile: String get() = "$appId.yml"

    /** Paths of the metadata inside the archive, under its top directory: named after [appId] as Flathub expects. */
    public val metainfoPath: String get() = "share/metainfo/$appId.metainfo.xml"
    public val desktopPath: String get() = "share/applications/$appId.desktop"
    public val iconPath: String
        get() = "share/icons/hicolor/${FlathubRepository.ICON_SIZE}x${FlathubRepository.ICON_SIZE}/apps/$appId.png"
    public val mimePath: String get() = "share/mime/packages/$appId.xml"

    /** Serialization constants. */
    public companion object {
        private const val serialVersionUID: Long = 1L
    }
}

/** One architecture's archive: a URL to download, or a file next to the manifest. */
public data class FlathubSource(
    public val arch: FlathubArch,
    public val location: String,
    public val isUrl: Boolean,
    public val sha256: String,
)

/**
 * The content of a Flathub repository (`github.com/flathub/<appId>`) for an app Flathub repackages
 * from its released `tar.gz`. Pure functions, shared by Gradle plugin and CLI.
 */
public object FlathubRepository {
    /** The installed icon's size: the largest raster icon `flatpak build-export` accepts. */
    public const val ICON_SIZE: Int = 512

    private val PLAIN_YAML = Regex("[A-Za-z0-9_./:=+@-]+")

    /** The installed icon: [png] as is, or scaled down to [ICON_SIZE] when larger. */
    public fun icon(png: ByteArray): ByteArray {
        val image = ImageIO.read(ByteArrayInputStream(png))
        if (image.width <= ICON_SIZE) return png
        val scaled =
            Thumbnails
                .of(image)
                .forceSize(ICON_SIZE, ICON_SIZE)
                .imageType(BufferedImage.TYPE_INT_ARGB)
                .asBufferedImage()
        return ByteArrayOutputStream().also { ImageIO.write(scaled, "png", it) }.toByteArray()
    }

    /** The metadata a `tar.gz` carries for Flathub, by path under its top directory. */
    public fun archiveFiles(
        spec: FlathubSpec,
        iconPng: ByteArray,
    ): Map<String, ByteArray> =
        buildMap {
            put(spec.desktopPath, desktopEntry(spec).toByteArray())
            put(spec.metainfoPath, metainfo(spec).toByteArray())
            put(spec.iconPath, icon(iconPng))
            mimeInfo(spec)?.let { put(spec.mimePath, it.toByteArray()) }
        }

    /** `{version}` and `{arch}` of [template] replaced. */
    public fun archiveUrl(
        template: String,
        version: String,
        arch: FlathubArch,
    ): String = template.replace("{version}", version).replace("{arch}", arch.archiveArch)

    /** Generates the Flathub YAML manifest (`<appId>.yml`) for [spec] and [sources]. */
    public fun manifest(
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

    /** Generates the `.desktop` entry for [spec]. */
    public fun desktopEntry(spec: FlathubSpec): String =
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

    /** Generates shared-mime-info XML for [spec], or null when [spec] has no MIME types. */
    public fun mimeInfo(spec: FlathubSpec): String? {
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

    /** `flathub.json`, only when the app is not built for every architecture Flathub builds. */
    public fun flathubJson(spec: FlathubSpec): String? {
        if (spec.arches.toSet() == FlathubArch.entries.toSet()) return null
        val arches = spec.arches.joinToString(", ") { "\"${it.flatpakArch}\"" }
        return "{\n  \"only-arches\": [$arches]\n}\n"
    }

    /** Generates the AppStream `<component>` metainfo XML for [spec]. */
    @Suppress("LongMethod")
    public fun metainfo(spec: FlathubSpec): String =
        buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine("""<component type="desktop-application">""")
            appendLine("  <id>${xml(spec.appId)}</id>")
            appendLine("  <metadata_license>CC0-1.0</metadata_license>")
            appendLine("  <project_license>${xml(spec.projectLicense)}</project_license>")
            appendLine()
            appendLine("  <name>${xml(spec.name)}</name>")
            appendLine("  <summary>${xml(spec.summary)}</summary>")
            appendLine("""  <developer id="${xml(spec.developerId)}">""")
            appendLine("    <name>${xml(spec.developerName)}</name>")
            appendLine("  </developer>")
            appendLine()
            appendLine("  <description>")
            descriptionXml(spec.description).forEach { appendLine("    $it") }
            appendLine("  </description>")
            appendLine()
            appendLine("  <screenshots>")
            spec.screenshots.forEachIndexed { index, shot ->
                appendLine(if (index == 0) """    <screenshot type="default">""" else "    <screenshot>")
                shot.caption?.let { appendLine("      <caption>${xml(it)}</caption>") }
                appendLine("      <image>${xml(shot.url)}</image>")
                appendLine("    </screenshot>")
            }
            appendLine("  </screenshots>")
            appendLine()
            appendLine("""  <launchable type="desktop-id">${xml(spec.appId)}.desktop</launchable>""")
            val urls =
                listOf(
                    "homepage" to spec.homepage,
                    "bugtracker" to spec.bugtrackerUrl,
                    "vcs-browser" to spec.vcsBrowserUrl,
                ).mapNotNull { (type, url) -> url?.let { type to it } }
            if (urls.isNotEmpty()) {
                appendLine()
                urls.forEach { (type, url) -> appendLine("""  <url type="$type">${xml(url)}</url>""") }
            }
            appendLine()
            appendLine("  <categories>")
            spec.categories.forEach { appendLine("    <category>${xml(it)}</category>") }
            appendLine("  </categories>")
            if (spec.keywords.isNotEmpty()) {
                appendLine("  <keywords>")
                spec.keywords.forEach { appendLine("    <keyword>${xml(it)}</keyword>") }
                appendLine("  </keywords>")
            }
            appendLine()
            appendLine("  <provides>")
            appendLine("    <binary>${xml(spec.command)}</binary>")
            spec.mimeTypes.forEach { appendLine("    <mediatype>${xml(it.type)}</mediatype>") }
            appendLine("  </provides>")
            appendLine()
            appendLine("  <supports>")
            appendLine("    <control>pointing</control>")
            appendLine("    <control>keyboard</control>")
            appendLine("  </supports>")
            if (spec.brandingLight != null || spec.brandingDark != null) {
                appendLine()
                appendLine("  <branding>")
                spec.brandingLight?.let {
                    appendLine("""    <color type="primary" scheme_preference="light">$it</color>""")
                }
                spec.brandingDark?.let {
                    appendLine("""    <color type="primary" scheme_preference="dark">$it</color>""")
                }
                appendLine("  </branding>")
            }
            appendLine()
            appendLine("""  <content_rating type="oars-1.1"/>""")
            appendLine()
            appendLine("  <releases>")
            appendLine("""    <release version="${xml(spec.version)}" date="${xml(spec.releaseDate)}"/>""")
            appendLine("  </releases>")
            appendLine("</component>")
        }

    /** Paragraphs separated by blank lines become `<p>`; a block of `- ` lines becomes a `<ul>`. */
    public fun descriptionXml(description: String): List<String> =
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
}

/** What Flathub's review or linter would reject in a [FlathubSpec] and its icon, checked before writing. */
public object FlathubChecks {
    private const val MAX_SUMMARY = 35
    private const val MIN_ICON_SIZE = 256
    private const val IHDR_WIDTH = 16
    private const val IHDR_HEIGHT = 20
    private const val IHDR_END = 24
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
    private val APP_ID = Regex("[A-Za-z_][A-Za-z0-9_-]*(\\.[A-Za-z_][A-Za-z0-9_-]*){2,}")
    private val COLOR = Regex("#[0-9a-fA-F]{6}")
    private val PRERELEASE = Regex("(alpha|beta|rc|pre(?:view)?|dev(?:el)?)", RegexOption.IGNORE_CASE)

    /** What Flathub's review or linter would reject, as messages; empty when the spec is fine. */
    public fun problems(spec: FlathubSpec): List<String> =
        buildList {
            if (!APP_ID.matches(spec.appId)) {
                add("appId '${spec.appId}' must be reverse DNS with at least three components (com.example.App)")
            }
            if (spec.summary.isBlank()) add("summary is required")
            if (spec.summary.length > MAX_SUMMARY) add("summary is longer than $MAX_SUMMARY characters")
            if (spec.summary.endsWith(".")) add("summary must not end with a period")
            if (spec.description.isBlank()) {
                add("description is required (flathub { description } or nativeDistributions.description)")
            }
            if (spec.projectLicense.isBlank()) add("projectLicense is required (SPDX, or LicenseRef-proprietary)")
            if (spec.developerName.isBlank()) {
                add("developerName is required (flathub { developerName } or nativeDistributions.vendor)")
            }
            if (spec.categories.isEmpty()) add("categories are required (flathub { categories } or linux.appCategory)")
            if (spec.screenshots.isEmpty()) add("at least one screenshot is required")
            if (spec.arches.isEmpty()) add("arches must not be empty")
            if (PRERELEASE.containsMatchIn(spec.version)) {
                add(
                    "release version '${spec.version}' reads as a pre-release, which Flathub's stable remote " +
                        "refuses (appstream-latest-release-is-prerelease): set flathub { releaseVersion }",
                )
            }
            listOfNotNull(spec.brandingLight, spec.brandingDark).filterNot(COLOR::matches).forEach {
                add("branding color '$it' must be #rrggbb")
            }
        }

    /** Width and height of a PNG, read from its IHDR chunk, or `null` when [bytes] is not one. */
    public fun pngSize(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < IHDR_END || !bytes.copyOfRange(0, PNG_SIGNATURE.size).contentEquals(PNG_SIGNATURE)) {
            return null
        }
        val buffer = ByteBuffer.wrap(bytes)
        return buffer.getInt(IHDR_WIDTH) to buffer.getInt(IHDR_HEIGHT)
    }

    /** The icon problem, if any: Flathub wants a square PNG of at least 256 px. */
    public fun iconProblem(bytes: ByteArray): String? {
        val (width, height) = pngSize(bytes) ?: return "the icon must be a PNG"
        return when {
            width != height -> "the icon must be square (it is ${width}x$height)"
            width < MIN_ICON_SIZE -> "the icon must be at least ${MIN_ICON_SIZE}px (it is ${width}px)"
            else -> null
        }
    }
}

/**
 * Reads the entry names of a `tar.gz`, enough to check that a released archive carries the
 * metadata of [FlathubRepository.archiveFiles].
 */
public object FlathubArchive {
    private const val BLOCK = 512
    private const val NAME_LENGTH = 100
    private const val SIZE_OFFSET = 124
    private const val SIZE_LENGTH = 12
    private const val TYPE_OFFSET = 156
    private const val MAGIC_OFFSET = 257
    private const val PREFIX_OFFSET = 345
    private const val PREFIX_LENGTH = 155
    private const val OCTAL_RADIX = 8
    private const val GNU_LONG_NAME = 'L'.code.toByte()
    private const val MAGIC = "ustar"
    private const val READ_BLOCKS = 64

    /** The paths of every entry of the gzipped tar [input], under the archive's top directory. */
    public fun entries(input: InputStream): List<String> {
        val tar = GZIPInputStream(input, BLOCK * READ_BLOCKS)
        val names = mutableListOf<String>()
        val header = ByteArray(BLOCK)
        var longName: String? = null
        while (tar.readNBytes(header, 0, BLOCK) == BLOCK && header.any { it != 0.toByte() }) {
            val size = field(header, SIZE_OFFSET, SIZE_LENGTH).trim().ifEmpty { "0" }.toLong(radix = OCTAL_RADIX)
            val padded = (size + BLOCK - 1) / BLOCK * BLOCK
            if (header[TYPE_OFFSET] == GNU_LONG_NAME) {
                longName = String(tar.readNBytes(size.toInt()), Charsets.UTF_8).trimEnd('\u0000')
                tar.skipNBytes(padded - size)
                continue
            }
            val name =
                longName ?: run {
                    val base = field(header, 0, NAME_LENGTH)
                    val ustar = field(header, MAGIC_OFFSET, MAGIC.length) == MAGIC
                    val prefix = if (ustar) field(header, PREFIX_OFFSET, PREFIX_LENGTH) else ""
                    if (prefix.isEmpty()) base else "$prefix/$base"
                }
            longName = null
            name.removePrefix("./").substringAfter('/', "").takeIf { it.isNotEmpty() }?.let(names::add)
            tar.skipNBytes(padded)
        }
        // Drain the stream, so a caller digesting it sees every byte.
        input.transferTo(OutputStream.nullOutputStream())
        return names
    }

    private fun field(
        header: ByteArray,
        offset: Int,
        length: Int,
    ): String {
        val end = (offset until offset + length).firstOrNull { header[it] == 0.toByte() } ?: (offset + length)
        return String(header, offset, end - offset, Charsets.UTF_8)
    }
}
