@file:Suppress("MagicNumber", "CyclomaticComplexMethod", "DestructuringDeclarationWithTooManyEntries")

package dev.nucleusframework.mediaplayer.linux

import dev.nucleusframework.mediaplayer.subtitle.StyledCueCodec
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import dev.nucleusframework.mediaplayer.subtitle.SubtitleSpan

/**
 * Turns the Pango markup GStreamer gives subtitles in (subparse, most demuxers) into styled cues.
 *
 * The native side sends each cue of a markup stream behind a U+0002 marker; a cue without it is
 * plain UTF-8 text. Parsing is lenient as subtitle files are: an unknown tag or attribute is
 * ignored, an unclosed tag runs to the end, an `&` that starts no entity is kept as is.
 */
internal object PangoMarkup {
    private const val MARKUP = '\u0002'
    private const val CUE = '\u0001'

    /** Rewrites the cues of the native side (split by U+0001) in [StyledCueCodec]'s format. */
    fun toCodec(encoded: String): String {
        if (MARKUP !in encoded) return encoded
        val cues =
            encoded.split(CUE).map { cue ->
                if (cue.startsWith(MARKUP)) parse(cue.substring(1)) else SubtitleCue(0, 0, cue)
            }
        return StyledCueCodec.encode(cues)
    }

    /** Parses one cue of Pango markup; spans are in UTF-16 offsets of the cue's text. */
    fun parse(markup: String): SubtitleCue {
        val text = StringBuilder()
        val runs = ArrayList<Run>()
        val stack = ArrayList<Pair<String, Style>>()

        fun current() = stack.lastOrNull()?.second ?: Style.Plain

        fun append(s: CharSequence) {
            if (s.isEmpty()) return
            val style = current()
            val last = runs.lastOrNull()
            if (last != null && last.style == style && last.end == text.length) {
                last.end += s.length
            } else {
                runs += Run(text.length, text.length + s.length, style)
            }
            text.append(s)
        }

        var i = 0
        while (i < markup.length) {
            val c = markup[i]
            when {
                c == '<' -> {
                    val close = markup.indexOf('>', i + 1)
                    if (close < 0) {
                        append("<")
                        i++
                        continue
                    }
                    tag(markup.substring(i + 1, close).trim(), stack)
                    i = close + 1
                }
                c == '&' -> {
                    val end = markup.indexOf(';', i + 1)
                    val decoded = if (end in (i + 2)..(i + MAX_ENTITY)) entity(markup.substring(i + 1, end)) else null
                    if (decoded != null) {
                        append(decoded)
                        i = end + 1
                    } else {
                        append("&")
                        i++
                    }
                }
                else -> {
                    val next = markup.indexOfAny(charArrayOf('<', '&'), i).let { if (it < 0) markup.length else it }
                    append(markup.substring(i, next))
                    i = next
                }
            }
        }
        // Trailing line breaks are not part of the cue.
        var length = text.length
        while (length > 0 && (text[length - 1] == '\n' || text[length - 1] == '\r')) length--
        val spans =
            runs.mapNotNull { run ->
                val end = minOf(run.end, length)
                if (run.style == Style.Plain || end <= run.start) null else run.style.span(run.start, end)
            }
        return SubtitleCue(0, 0, text.substring(0, length), spans)
    }

    /** Opens or closes [tag] (the text between `<` and `>`) on [stack] of open tags and their styles. */
    private fun tag(
        tag: String,
        stack: MutableList<Pair<String, Style>>,
    ) {
        if (tag.startsWith('/')) {
            // Closes the innermost open tag of that name and every tag left open inside it.
            val name = tag.substring(1).trim().lowercase()
            val at = stack.indexOfLast { it.first == name }
            if (at >= 0) stack.subList(at, stack.size).clear()
            return
        }
        if (tag.isEmpty() || tag.startsWith('!') || tag.startsWith('?') || tag.endsWith('/')) return
        val name = tag.takeWhile { !it.isWhitespace() }.lowercase()
        val parent = stack.lastOrNull()?.second ?: Style.Plain
        stack += name to parent.apply(name, attributes(tag.substring(name.length)))
    }

    private fun attributes(source: String): Map<String, String> {
        val result = HashMap<String, String>()
        ATTRIBUTE.findAll(source).forEach { m ->
            val value = m.groupValues[2].ifEmpty { m.groupValues[3] }
            val key = m.groupValues[1].lowercase().replace('-', '_')
            result[key] = value.replace(ENTITY) { e -> entity(e.groupValues[1]) ?: e.value }
        }
        return result
    }

    private fun entity(name: String): String? =
        when {
            name == "amp" -> "&"
            name == "lt" -> "<"
            name == "gt" -> ">"
            name == "quot" -> "\""
            name == "apos" -> "'"
            name == "nbsp" -> "\u00A0"
            name.startsWith("#x") || name.startsWith("#X") -> codePoint(name.substring(2).toIntOrNull(HEX))
            name.startsWith("#") -> codePoint(name.substring(1).toIntOrNull())
            else -> null
        }

    // Control characters other than tab and line feed are refused: they could break StyledCueCodec.
    private fun codePoint(value: Int?): String? =
        value
            ?.takeIf { Character.isValidCodePoint(it) && (it >= ' '.code || it == '\n'.code || it == '\t'.code) }
            ?.let { String(Character.toChars(it)) }

    /** Pango's colour forms: `#RGB`, `#RRGGBB`, `#RRGGBBAA`, `#RRRRGGGGBBBB`, or a basic name. */
    @Suppress("MagicNumber") // digit counts and channel shifts of the colour forms
    internal fun color(value: String): Int? {
        val v = value.trim().lowercase()
        if (!v.startsWith('#')) return NAMED_COLORS[v]
        val hex = v.substring(1)
        if (hex.any { Character.digit(it, HEX) < 0 }) return null

        fun channel(
            from: Int,
            digits: Int,
        ): Int {
            val raw = hex.substring(from, from + digits).toInt(HEX)
            return when (digits) {
                1 -> raw * 0x11
                2 -> raw
                else -> raw shr 8
            }
        }
        val (r, g, b, a) =
            when (hex.length) {
                3 -> listOf(channel(0, 1), channel(1, 1), channel(2, 1), OPAQUE)
                6 -> listOf(channel(0, 2), channel(2, 2), channel(4, 2), OPAQUE)
                8 -> listOf(channel(0, 2), channel(2, 2), channel(4, 2), channel(6, 2))
                12 -> listOf(channel(0, 4), channel(4, 4), channel(8, 4), OPAQUE)
                else -> return null
            }
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** A Pango `size` as a factor: a keyword, `smaller` / `larger` or a percentage; absolute sizes are ignored. */
    private fun relativeSize(
        value: String,
        parent: Float?,
    ): Float? {
        val v = value.trim().lowercase()
        val base = parent ?: 1f
        return when {
            v == "smaller" -> base / SCALE_STEP
            v == "larger" -> base * SCALE_STEP
            v.endsWith('%') ->
                v
                    .dropLast(1)
                    .trim()
                    .toFloatOrNull()
                    ?.let { it / PERCENT * base }
            else -> SIZE_KEYWORDS[v] ?: parent
        }
    }

    private data class Style(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val strikethrough: Boolean = false,
        val color: Int? = null,
        val backgroundColor: Int? = null,
        val relativeSize: Float? = null,
        val fontFamily: String? = null,
    ) {
        fun span(
            start: Int,
            end: Int,
        ) = SubtitleSpan(
            start = start,
            end = end,
            bold = bold,
            italic = italic,
            underline = underline,
            strikethrough = strikethrough,
            color = color,
            backgroundColor = backgroundColor,
            relativeSize = relativeSize,
            fontFamily = fontFamily,
        )

        fun apply(
            tag: String,
            attrs: Map<String, String>,
        ): Style =
            when (tag) {
                "b" -> copy(bold = true)
                "i" -> copy(italic = true)
                "u" -> copy(underline = true)
                "s" -> copy(strikethrough = true)
                "big" -> copy(relativeSize = (relativeSize ?: 1f) * SCALE_STEP)
                "small" -> copy(relativeSize = (relativeSize ?: 1f) / SCALE_STEP)
                "tt" -> copy(fontFamily = "monospace")
                "span" -> attrs.entries.fold(this) { style, (key, value) -> style.attribute(key, value.trim()) }
                else -> this
            }

        /** Applies one attribute of a `<span>`; an unknown one or an unreadable value changes nothing. */
        private fun attribute(
            key: String,
            value: String,
        ): Style {
            val lower = value.lowercase()
            return when (key) {
                "foreground", "fgcolor", "color" -> PangoMarkup.color(value)?.let { copy(color = it) } ?: this
                "background", "bgcolor" -> PangoMarkup.color(value)?.let { copy(backgroundColor = it) } ?: this
                "font_family", "face" -> copy(fontFamily = value.ifEmpty { null })
                "size" -> copy(relativeSize = PangoMarkup.relativeSize(value, relativeSize))
                "weight" -> copy(bold = lower.toIntOrNull()?.let { it >= BOLD_WEIGHT } ?: (lower in BOLD_WEIGHTS))
                "style" -> copy(italic = lower == "italic" || lower == "oblique")
                "underline" -> copy(underline = lower != "none" && lower != "false")
                "strikethrough" -> copy(strikethrough = lower == "true")
                else -> this
            }
        }

        companion object {
            val Plain = Style()
        }
    }

    private class Run(
        val start: Int,
        var end: Int,
        val style: Style,
    )

    private val ATTRIBUTE = Regex("""([A-Za-z_][\w-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val ENTITY = Regex("""&(#?\w+);""")
    private val BOLD_WEIGHTS = setOf("bold", "semibold", "ultrabold", "heavy", "ultraheavy")

    private const val HEX = 16
    private const val MAX_ENTITY = 10
    private const val OPAQUE = 0xFF
    private const val PERCENT = 100f
    private const val SCALE_STEP = 1.2f
    private const val BOLD_WEIGHT = 600

    // CSS / Pango absolute size keywords, as factors of `medium`.
    @Suppress("MagicNumber")
    private val SIZE_KEYWORDS =
        mapOf(
            "xx-small" to 0.5787f,
            "x-small" to 0.6944f,
            "small" to 0.8333f,
            "medium" to 1f,
            "large" to 1.2f,
            "x-large" to 1.44f,
            "xx-large" to 1.728f,
        )

    @Suppress("MagicNumber")
    private val NAMED_COLORS =
        mapOf(
            "black" to 0xFF000000.toInt(),
            "white" to 0xFFFFFFFF.toInt(),
            "red" to 0xFFFF0000.toInt(),
            "lime" to 0xFF00FF00.toInt(),
            "green" to 0xFF008000.toInt(),
            "blue" to 0xFF0000FF.toInt(),
            "yellow" to 0xFFFFFF00.toInt(),
            "cyan" to 0xFF00FFFF.toInt(),
            "aqua" to 0xFF00FFFF.toInt(),
            "magenta" to 0xFFFF00FF.toInt(),
            "fuchsia" to 0xFFFF00FF.toInt(),
            "gray" to 0xFF808080.toInt(),
            "grey" to 0xFF808080.toInt(),
            "silver" to 0xFFC0C0C0.toInt(),
            "maroon" to 0xFF800000.toInt(),
            "olive" to 0xFF808000.toInt(),
            "navy" to 0xFF000080.toInt(),
            "purple" to 0xFF800080.toInt(),
            "teal" to 0xFF008080.toInt(),
            "orange" to 0xFFFFA500.toInt(),
        )
}
