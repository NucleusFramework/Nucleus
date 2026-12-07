package dev.nucleusframework.window.tao.clipboard

import java.io.File
import java.net.URI
import java.nio.charset.Charset

// ── text/html ───────────────────────────────────────────────────────────────
// Raw HTML, no header. Chromium writes it as UTF-8 prefixed with a charset
// `<meta>` (Firefox decodes it as UTF-8 without one only by luck: LibreOffice,
// Evolution and older GTK apps fall back to Latin-1), and strips that prefix on
// read; we do the same, with Chromium's exact prefix so both strip each other's.
// Firefox and some Mozilla-derived apps used to write UTF-16 with a BOM, which
// Chromium still accepts, so reads do too.

/** The `<meta>` Chromium puts before the HTML it writes on Linux. */
private const val UTF8_META = "<meta http-equiv=\"content-type\" content=\"text/html; charset=utf-8\">"

private val CharsetDeclaration = Regex("<meta\\b[^>]*charset", RegexOption.IGNORE_CASE)

/** A leading charset `<meta>`, in any of the spellings browsers write. */
private val LeadingCharsetMeta = Regex("^\\s*<meta\\b[^>]*charset[^>]*>", RegexOption.IGNORE_CASE)

/** [html] as written to `text/html`: UTF-8, with [UTF8_META] in front unless it declares a charset already. */
internal fun encodeLinuxHtml(html: String): ByteArray =
    (if (CharsetDeclaration.containsMatchIn(html)) html else UTF8_META + html).toByteArray(Charsets.UTF_8)

/** A `text/html` selection as a String: UTF-16 when it starts with a BOM, else UTF-8; trailing NULs dropped. */
internal fun decodeLinuxHtml(bytes: ByteArray): String {
    val (bom, charset) =
        Boms.firstOrNull { (bom, _) -> bytes.startsWith(bom) } ?: (ByteArray(0) to Charsets.UTF_8)
    return String(bytes, bom.size, bytes.size - bom.size, charset).trimEnd('\u0000')
}

/** Byte-order marks `text/html` may start with, and what they say. */
private val Boms: List<Pair<ByteArray, Charset>> =
    listOf(
        "\uFEFF".toByteArray(Charsets.UTF_16LE) to Charsets.UTF_16LE,
        "\uFEFF".toByteArray(Charsets.UTF_16BE) to Charsets.UTF_16BE,
        "\uFEFF".toByteArray(Charsets.UTF_8) to Charsets.UTF_8,
    )

/**
 * The fragment of a `text/html` String: the part between the
 * `<!--StartFragment-->` markers when there are any, else the whole HTML
 * without a leading charset `<meta>` (as AWT, which has no notion of a
 * fragment here, would return it, minus the browser's prefix).
 */
internal fun linuxHtmlFragment(html: String): String =
    fragmentBetweenMarkers(html) ?: html.replaceFirst(LeadingCharsetMeta, "")

private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

// ── Files ───────────────────────────────────────────────────────────────────

/** `file:///…` URI of [file], the form freedesktop readers expect (`File.toURI()` gives `file:/…`). */
internal fun fileUri(file: File): String =
    file.absoluteFile
        .toPath()
        .toUri()
        .toString()

/** `text/uri-list`: one URI per line, CRLF-terminated (RFC 2483). */
internal fun encodeUriList(files: List<File>): ByteArray =
    files.joinToString("") { fileUri(it) + "\r\n" }.toByteArray(Charsets.UTF_8)

/** `x-special/gnome-copied-files`: `copy`, then one URI per line. */
internal fun encodeGnomeCopiedFiles(files: List<File>): ByteArray =
    (listOf("copy") + files.map(::fileUri)).joinToString("\n").toByteArray(Charsets.UTF_8)

/** Newline- or CRLF-separated `file://` URIs to local files, skipping comments and anything remote. */
internal fun parseUriList(uriList: String?): List<File> =
    uriList
        ?.lineSequence()
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() && !it.startsWith("#") }
        ?.mapNotNull { line -> runCatching { URI(line) }.getOrNull() }
        ?.filter { it.scheme == "file" }
        ?.mapNotNull { uri -> runCatching { File(uri) }.getOrNull() }
        ?.toList()
        .orEmpty()
