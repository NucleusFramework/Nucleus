package dev.nucleusframework.mediaplayer.subtitle

import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi

/**
 * How native and JavaScript engines hand styled cues to Kotlin in one string.
 *
 * Cues are split by U+0001. A cue with no U+001F is its plain text (what every engine sent
 * before). Otherwise its fields, split by U+001F, are: text, line, line type (`f` fraction,
 * `n` line number), line anchor, position, position anchor, size, text alignment (anchors and
 * alignment as `s` start, `m` middle, `e` end), window colour (ARGB hex), then the spans split by
 * U+001E, each `start,end,flags,color,background,relativeSize,fontFamily` (flags: 1 bold,
 * 2 italic, 4 underline, 8 strike-through; colours ARGB hex; an empty field is unset; the font
 * family last, as it may hold commas). Missing trailing fields are unset.
 */
@InternalMediaPlayerApi
public object StyledCueCodec {
    /** Reads cues written in this format; an empty string is no cue. */
    public fun decode(encoded: String): List<SubtitleCue> =
        if (encoded.isEmpty()) emptyList() else encoded.split(CUE).map(::decodeCue)

    /** Writes [cues] in this format (their times are not kept). */
    public fun encode(cues: List<SubtitleCue>): String = cues.joinToString(CUE.toString(), transform = ::encodeCue)

    private fun decodeCue(cue: String): SubtitleCue {
        if (FIELD !in cue) return SubtitleCue(0, 0, cue)
        val f = cue.split(FIELD)

        fun at(i: Int) = f.getOrNull(i).orEmpty()
        val layout =
            SubtitleLayout(
                line = float(at(F_LINE)),
                lineType =
                    if (at(F_LINE_TYPE) ==
                        "n"
                    ) {
                        SubtitleLayout.LineType.NUMBER
                    } else {
                        SubtitleLayout.LineType.FRACTION
                    },
                lineAnchor = anchor(at(F_LINE_ANCHOR), SubtitleLayout.Anchor.START),
                position = float(at(F_POSITION)),
                positionAnchor = anchor(at(F_POSITION_ANCHOR), SubtitleLayout.Anchor.MIDDLE),
                size = float(at(F_SIZE)),
                textAlignment =
                    when (at(F_ALIGNMENT)) {
                        "s" -> SubtitleLayout.TextAlignment.START
                        "e" -> SubtitleLayout.TextAlignment.END
                        else -> SubtitleLayout.TextAlignment.CENTER
                    },
                windowColor = color(at(F_WINDOW)),
            )
        val spans = if (at(F_SPANS).isEmpty()) emptyList() else at(F_SPANS).split(SPAN).mapNotNull(::decodeSpan)
        return SubtitleCue(0, 0, at(F_TEXT), spans, layout)
    }

    private fun decodeSpan(span: String): SubtitleSpan? {
        val f = span.split(',', limit = SPAN_FIELDS)
        val start = f.getOrNull(S_START)?.toIntOrNull() ?: return null
        val end = f.getOrNull(S_END)?.toIntOrNull() ?: return null
        val flags = f.getOrNull(S_FLAGS)?.toIntOrNull() ?: 0
        return SubtitleSpan(
            start = start,
            end = end,
            bold = flags and BOLD != 0,
            italic = flags and ITALIC != 0,
            underline = flags and UNDERLINE != 0,
            strikethrough = flags and STRIKE != 0,
            color = color(f.getOrNull(S_COLOR).orEmpty()),
            backgroundColor = color(f.getOrNull(S_BACKGROUND).orEmpty()),
            relativeSize = f.getOrNull(S_SIZE)?.toFloatOrNull(),
            fontFamily = f.getOrNull(S_FONT)?.takeIf { it.isNotEmpty() },
        )
    }

    private fun encodeCue(cue: SubtitleCue): String {
        val l = cue.layout
        if (cue.spans.isEmpty() && l == SubtitleLayout.Default && FIELD !in cue.text) return cue.text
        val spans =
            cue.spans.joinToString(SPAN.toString()) { s ->
                val flags =
                    (if (s.bold) BOLD else 0) or (if (s.italic) ITALIC else 0) or
                        (if (s.underline) UNDERLINE else 0) or (if (s.strikethrough) STRIKE else 0)
                listOf(
                    s.start.toString(),
                    s.end.toString(),
                    flags.toString(),
                    s.color?.let(::hex).orEmpty(),
                    s.backgroundColor?.let(::hex).orEmpty(),
                    s.relativeSize?.toString().orEmpty(),
                    s.fontFamily.orEmpty(),
                ).joinToString(",")
            }
        return listOf(
            cue.text.replace(FIELD, ' '),
            unset(l.line),
            if (l.lineType == SubtitleLayout.LineType.NUMBER) "n" else "f",
            anchor(l.lineAnchor),
            unset(l.position),
            anchor(l.positionAnchor),
            unset(l.size),
            when (l.textAlignment) {
                SubtitleLayout.TextAlignment.START -> "s"
                SubtitleLayout.TextAlignment.CENTER -> "m"
                SubtitleLayout.TextAlignment.END -> "e"
            },
            l.windowColor?.let(::hex).orEmpty(),
            spans,
        ).joinToString(FIELD.toString())
    }

    private fun float(value: String): Float = value.toFloatOrNull() ?: SubtitleLayout.UNSET

    private fun unset(value: Float): String = if (value == SubtitleLayout.UNSET) "" else value.toString()

    private fun anchor(
        value: String,
        default: SubtitleLayout.Anchor,
    ): SubtitleLayout.Anchor =
        when (value) {
            "s" -> SubtitleLayout.Anchor.START
            "m" -> SubtitleLayout.Anchor.MIDDLE
            "e" -> SubtitleLayout.Anchor.END
            else -> default
        }

    private fun anchor(value: SubtitleLayout.Anchor): String =
        when (value) {
            SubtitleLayout.Anchor.START -> "s"
            SubtitleLayout.Anchor.MIDDLE -> "m"
            SubtitleLayout.Anchor.END -> "e"
        }

    private fun color(value: String): Int? = value.toLongOrNull(HEX)?.toInt()

    private fun hex(value: Int): String = (value.toLong() and ARGB_MASK).toString(HEX)

    private const val CUE = '\u0001'
    private const val FIELD = '\u001f'
    private const val SPAN = '\u001e'
    private const val F_TEXT = 0
    private const val F_LINE = 1
    private const val F_LINE_TYPE = 2
    private const val F_LINE_ANCHOR = 3
    private const val F_POSITION = 4
    private const val F_POSITION_ANCHOR = 5
    private const val F_SIZE = 6
    private const val F_ALIGNMENT = 7
    private const val F_WINDOW = 8
    private const val F_SPANS = 9
    private const val S_START = 0
    private const val S_END = 1
    private const val S_FLAGS = 2
    private const val S_COLOR = 3
    private const val S_BACKGROUND = 4
    private const val S_SIZE = 5
    private const val S_FONT = 6
    private const val SPAN_FIELDS = 7
    private const val BOLD = 1
    private const val ITALIC = 2
    private const val UNDERLINE = 4
    private const val STRIKE = 8
    private const val HEX = 16
    private const val ARGB_MASK = 0xFFFFFFFFL
}
