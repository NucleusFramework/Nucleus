package dev.nucleusframework.window.tao.clipboard

import java.awt.datatransfer.DataFlavor

// Codecs between the Win32 clipboard's raw formats and JVM values. Pure
// functions, no JNI: `TaoWindowsAwtClipboard` moves the bytes, these give them a
// meaning. Unit-tested in `TaoWindowsClipboardFormatsTest`.

/** `text/html` as a String, no `document` parameter: answered with the fragment, like the `fragment` flavor. */
internal val HtmlStringFlavor: DataFlavor = DataFlavor("text/html; class=java.lang.String", "HTML")

/** RTF as raw bytes — the flavor Swing's `RTFEditorKit` reads. */
internal val RtfStreamFlavor: DataFlavor = DataFlavor("text/rtf; class=java.io.InputStream", "Rich Text Format")

/** RTF as a String (7-bit RTF, decoded ISO-8859-1 so the bytes round-trip). */
internal val RtfStringFlavor: DataFlavor = DataFlavor("text/rtf; class=java.lang.String", "Rich Text Format")

// ── CF_UNICODETEXT ──────────────────────────────────────────────────────────

/** UTF-16LE up to the first NUL code unit (the payload may be padded past it). */
internal fun decodeUnicodeText(bytes: ByteArray): String {
    var end = 0
    while (end + 1 < bytes.size && (bytes[end].toInt() != 0 || bytes[end + 1].toInt() != 0)) end += 2
    return String(bytes, 0, end, Charsets.UTF_16LE)
}

/** UTF-16LE plus the NUL terminator CF_UNICODETEXT requires. */
internal fun encodeUnicodeText(text: String): ByteArray = (text + '\u0000').toByteArray(Charsets.UTF_16LE)

// ── Rich Text Format ────────────────────────────────────────────────────────

/** RTF bytes up to the first NUL. */
internal fun trimAtNul(bytes: ByteArray): ByteArray {
    val end = bytes.indexOf(0)
    return if (end < 0) bytes else bytes.copyOf(end)
}

/** RTF plus a NUL terminator, which C readers rely on. */
internal fun encodeRtf(rtf: ByteArray): ByteArray = trimAtNul(rtf) + 0

// ── CF_HTML ("HTML Format") ─────────────────────────────────────────────────
// https://learn.microsoft.com/windows/win32/dataxchg/html-clipboard-format
// An ASCII header of `Key:value` lines, then UTF-8 HTML. The offsets are UTF-8
// *byte* offsets from the start of the data. StartHTML / EndHTML may be -1 (no
// context), values are often zero-padded to a fixed width, and readers must
// not trust them blindly: the data block may be padded past EndHTML.

/** What a CF_HTML payload holds. [document] is the whole context (StartHTML..EndHTML). */
internal data class CfHtml(
    val fragment: String,
    val document: String,
    val selection: String?,
)

private const val START_FRAGMENT_MARKER = "<!--StartFragment-->"
private const val END_FRAGMENT_MARKER = "<!--EndFragment-->"

/** `Key:value` header lines, each followed by its line break(s). */
private val CfHtmlHeaderLine = Regex("([A-Za-z]+):([^\r\n]*)[\r\n]*")

/**
 * The numeric header values of a CF_HTML payload and where the HTML starts.
 * The header is ASCII, so a Latin-1 view keeps byte and char indices equal.
 */
private fun parseCfHtmlHeader(data: ByteArray): Pair<Map<String, Int>, Int> {
    val latin1 = String(data, Charsets.ISO_8859_1)
    val header = HashMap<String, Int>()
    var position = 0
    while (true) {
        val line = CfHtmlHeaderLine.matchAt(latin1, position) ?: break
        line.groupValues[2]
            .trim()
            .toIntOrNull()
            ?.let { header[line.groupValues[1]] = it }
        position = line.range.last + 1
    }
    return header to position
}

/** Parses a CF_HTML payload; null when it holds no HTML at all. */
internal fun decodeCfHtml(raw: ByteArray): CfHtml? {
    val data = trimAtNul(raw)
    val (header, bodyStart) = parseCfHtmlHeader(data)
    if (bodyStart >= data.size) return null

    fun range(
        startKey: String,
        endKey: String,
    ): IntRange? {
        val start = header[startKey] ?: return null
        val end = header[endKey] ?: return null
        return if (start in bodyStart..end && end <= data.size) start until end else null
    }

    fun text(range: IntRange): String = String(data, range.first, range.last + 1 - range.first, Charsets.UTF_8)

    val documentRange = range("StartHTML", "EndHTML") ?: (bodyStart until data.size)
    val document = text(documentRange)
    val fragment =
        range("StartFragment", "EndFragment")?.let(::text)
            ?: fragmentBetweenMarkers(document)
            ?: document
    val selection = range("StartSelection", "EndSelection")?.let(::text)
    return CfHtml(fragment = fragment, document = document, selection = selection)
}

/** The HTML between `<!--StartFragment-->` and `<!--EndFragment-->`, or null without both markers. */
internal fun fragmentBetweenMarkers(document: String): String? {
    val start = document.indexOf(START_FRAGMENT_MARKER)
    val end = document.indexOf(END_FRAGMENT_MARKER)
    return if (start >= 0 && end >= start) document.substring(start + START_FRAGMENT_MARKER.length, end) else null
}

/**
 * Builds a CF_HTML payload from [html], a fragment or a whole document:
 * - markers already present are kept and give the fragment;
 * - a document with a `<body>` gets the markers inside its body;
 * - anything else is wrapped in `<html><body>`.
 *
 * Offsets are written zero-padded to ten digits, so the header has a fixed
 * size, and a NUL terminator follows EndHTML for readers that use `strlen`.
 */
internal fun encodeCfHtml(html: String): ByteArray {
    val document = withFragmentMarkers(html)
    val documentBytes = document.toByteArray(Charsets.UTF_8)
    val fragmentStart = utf8Length(document, document.indexOf(START_FRAGMENT_MARKER)) + START_FRAGMENT_MARKER.length
    val fragmentEnd = utf8Length(document, document.indexOf(END_FRAGMENT_MARKER))

    fun header(
        startHtml: Int,
        endHtml: Int,
        startFragment: Int,
        endFragment: Int,
    ): String =
        "Version:0.9\r\n" +
            "StartHTML:${pad(startHtml)}\r\n" +
            "EndHTML:${pad(endHtml)}\r\n" +
            "StartFragment:${pad(startFragment)}\r\n" +
            "EndFragment:${pad(endFragment)}\r\n"

    val headerLength = header(0, 0, 0, 0).length
    val bytes =
        header(
            startHtml = headerLength,
            endHtml = headerLength + documentBytes.size,
            startFragment = headerLength + fragmentStart,
            endFragment = headerLength + fragmentEnd,
        ).toByteArray(Charsets.US_ASCII)
    return bytes + documentBytes + 0
}

/** CF_HTML offsets are written ten digits wide, so the header length does not depend on them. */
private const val OFFSET_DIGITS = 10

private fun pad(value: Int): String = value.toString().padStart(OFFSET_DIGITS, '0')

private fun utf8Length(
    text: String,
    endIndex: Int,
): Int = text.substring(0, endIndex).toByteArray(Charsets.UTF_8).size

private val BodyOpen = Regex("<body\\b[^>]*>", RegexOption.IGNORE_CASE)
private val BodyClose = Regex("</body\\s*>", RegexOption.IGNORE_CASE)

private fun withFragmentMarkers(html: String): String {
    val start = html.indexOf(START_FRAGMENT_MARKER)
    if (start >= 0 && html.indexOf(END_FRAGMENT_MARKER, start) >= 0) return html
    val bodyOpen = BodyOpen.find(html)
    val bodyClose = bodyOpen?.let { BodyClose.find(html, it.range.last + 1) }
    if (bodyOpen != null && bodyClose != null) {
        return html.substring(0, bodyOpen.range.last + 1) +
            START_FRAGMENT_MARKER +
            html.substring(bodyOpen.range.last + 1, bodyClose.range.first) +
            END_FRAGMENT_MARKER +
            html.substring(bodyClose.range.first)
    }
    return "<html>\r\n<body>\r\n$START_FRAGMENT_MARKER$html$END_FRAGMENT_MARKER\r\n</body>\r\n</html>"
}
