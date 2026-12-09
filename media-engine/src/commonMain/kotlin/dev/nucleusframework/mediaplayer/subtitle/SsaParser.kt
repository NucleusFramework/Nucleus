/*
 * Derived from Media3's SsaParser (androidx.media3.extractor.text.ssa, Media3 1.10.1),
 * Copyright (C) 2017 The Android Open Source Project, Apache License 2.0.
 */

// A port of Media3's format state machine: kept close to the original.
@file:Suppress(
    "MagicNumber",
    "CyclomaticComplexMethod",
    "DestructuringDeclarationWithTooManyEntries",
    "LoopWithTooManyJumpStatements",
)

package dev.nucleusframework.mediaplayer.subtitle

/**
 * The player's default subtitle text size as a fraction of the video height (Media3's
 * `DEFAULT_TEXT_SIZE_HEIGHT_RATIO`); [SubtitleSpan.relativeSize] is a factor of it.
 */
internal const val DEFAULT_SUBTITLE_HEIGHT_FRACTION: Float = 0.0533f

/**
 * Parses SSA / ASS subtitles: `[Script Info]` play resolution, `[V4+ Styles]` (and legacy
 * `[V4 Styles]`) and the `Dialogue:` lines of `[Events]`, with the `\pos`, `\move`, `\an` and
 * `\a` overrides, and the inline `\b`, `\i`, `\u`, `\s`, `\c`, `\fs`, `\fn` and `\r` as spans.
 * Other override tags are dropped. Each dialogue line gives one cue, in file order;
 * cues that overlap in time are all shown together by the renderer.
 */
internal object SsaParser {
    private const val FORMAT_LINE_PREFIX = "Format:"
    private const val STYLE_LINE_PREFIX = "Style:"
    private const val DIALOGUE_LINE_PREFIX = "Dialogue:"

    /** Distance from the edge of a cue placed by alignment alone (Media3's default margin). */
    private const val DEFAULT_MARGIN = 0.05f

    /** The alignment ASS applies when neither the style nor an override sets one. */
    private const val DEFAULT_ALIGNMENT = 2

    // An override tag and its argument, up to the next tag: \b1, \1c&HFF&, \fnArial, \r.
    private val INLINE_TAG = Regex("""\\(1c|c|fs|fn|b|i|u|s|r)(?![a-z])([^\\]*)""")
    private val INLINE_STYLE_TAG = Regex("""\\(1c|c|fs|fn|b|i|u|s|r)(?![a-z])""")
    private const val BOLD_WEIGHT = 700
    private val TIMECODE = Regex("""(?:(\d+):)?(\d+):(\d+)[:.](\d+)""")

    private enum class Section { NONE, SCRIPT_INFO, STYLES, LEGACY_STYLES, EVENTS }

    fun parse(content: String): SubtitleCueList {
        var section = Section.NONE
        var playResX: Float? = null
        var playResY: Float? = null
        val styles = HashMap<String, SsaStyle>()
        var styleFormat: SsaStyleFormat? = null
        var dialogueFormat: SsaDialogueFormat? = null
        val cues = ArrayList<SubtitleCue>()
        var screen: Screen? = null

        for (rawLine in content.removePrefix("\uFEFF").lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(';')) continue
            if (line.startsWith('[') && line.endsWith(']')) {
                section =
                    when (line.lowercase()) {
                        "[script info]" -> Section.SCRIPT_INFO
                        "[v4+ styles]" -> Section.STYLES
                        "[v4 styles]" -> Section.LEGACY_STYLES
                        "[events]" -> Section.EVENTS
                        else -> Section.NONE
                    }
                styleFormat = null
                continue
            }
            when (section) {
                Section.SCRIPT_INFO -> {
                    val key = line.substringBefore(':', missingDelimiterValue = "").trim().lowercase()
                    val value =
                        line
                            .substringAfter(':')
                            .trim()
                            .toFloatOrNull()
                            ?.takeIf { it > 0f }
                    when (key) {
                        "playresx" -> playResX = value ?: playResX
                        "playresy" -> playResY = value ?: playResY
                    }
                }

                Section.STYLES, Section.LEGACY_STYLES ->
                    if (line.startsWith(FORMAT_LINE_PREFIX)) {
                        styleFormat = SsaStyleFormat.fromFormatLine(line)
                    } else if (line.startsWith(STYLE_LINE_PREFIX)) {
                        val format = styleFormat ?: continue
                        SsaStyle
                            .fromStyleLine(line, format, legacyAlignment = section == Section.LEGACY_STYLES)
                            ?.let { styles[it.name] = it }
                    }

                Section.EVENTS ->
                    if (line.startsWith(FORMAT_LINE_PREFIX)) {
                        dialogueFormat = SsaDialogueFormat.fromFormatLine(line)
                    } else if (line.startsWith(DIALOGUE_LINE_PREFIX)) {
                        val format = dialogueFormat ?: continue
                        val resolved = screen ?: Screen.of(playResX, playResY).also { screen = it }
                        parseDialogueLine(line, format, styles, resolved)?.let(cues::add)
                    }

                Section.NONE -> Unit
            }
        }
        return SubtitleCueList(cues)
    }

    /** The script's coordinate space: `PlayResX` x `PlayResY`. */
    private class Screen(
        val width: Float,
        val height: Float,
    ) {
        companion object {
            /** Fills a missing play resolution the way VSFilter and libass do (384x288 by default). */
            fun of(
                width: Float?,
                height: Float?,
            ): Screen =
                when {
                    width != null && height != null -> Screen(width, height)
                    width != null -> Screen(width, if (width == 1280f) 1024f else width * 3f / 4f)
                    height != null -> Screen(if (height == 1024f) 1280f else height * 4f / 3f, height)
                    else -> Screen(384f, 288f)
                }
        }
    }

    private fun parseDialogueLine(
        line: String,
        format: SsaDialogueFormat,
        styles: Map<String, SsaStyle>,
        screen: Screen,
    ): SubtitleCue? {
        // The text is the last column and may itself contain commas.
        val values = line.substring(DIALOGUE_LINE_PREFIX.length).split(',', limit = format.length)
        if (values.size != format.length) return null
        val start = parseTimecodeMs(values[format.startTimeIndex]) ?: return null
        val end = parseTimecodeMs(values[format.endTimeIndex]) ?: return null
        if (end <= start) return null

        val style = if (format.styleIndex >= 0) styles[values[format.styleIndex].trim()] else null
        val rawText = values[format.textIndex]
        val overrides = SsaOverrides.parseFromDialogue(rawText)
        val (text, inlineSpans) = inlineStyled(rawText, style, screen)
        val spans = inlineSpans ?: listOfNotNull(style?.let { styleSpan(it, text.length, screen) })
        return SubtitleCue(
            startTime = start,
            endTime = end,
            text = text,
            spans = spans,
            layout = layout(style, overrides, screen),
        )
    }

    /**
     * The cue text with the escapes resolved and, when the text sets inline styles (`\b`, `\i`,
     * `\u`, `\s`, `\c` / `\1c`, `\fs`, `\fn`, `\r`), one span per run of text with the
     * style in force there (null spans when it sets none: the cue style is one span).
     */
    private fun inlineStyled(
        rawText: String,
        style: SsaStyle?,
        screen: Screen,
    ): Pair<String, List<SubtitleSpan>?> {
        val base = InlineStyle.of(style)
        var current = base
        var styled = false
        val text = StringBuilder()
        val spans = mutableListOf<SubtitleSpan>()
        var index = 0
        while (index < rawText.length) {
            val open = rawText.indexOf('{', index)
            val close = if (open >= 0) rawText.indexOf('}', open) else -1
            val runEnd = if (close >= 0) open else rawText.length
            val start = text.length
            text.append(unescape(rawText.substring(index, runEnd)))
            if (text.length > start) spans += current.span(start, text.length, screen)
            if (close < 0) break
            val block = rawText.substring(open + 1, close)
            val next = current.apply(block, base)
            if (next != current || INLINE_STYLE_TAG.containsMatchIn(block)) styled = true
            current = next
            index = close + 1
        }
        val plain = text.toString()
        return plain to if (styled) spans.filter { it != SubtitleSpan(it.start, it.end) } else null
    }

    private fun unescape(text: String): String = text.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", "\u00A0")

    /** The character style an SSA cue has at one point of its text. */
    private data class InlineStyle(
        val bold: Boolean,
        val italic: Boolean,
        val underline: Boolean,
        val strikeout: Boolean,
        val color: Int?,
        val background: Int?,
        val fontSize: Float?,
        val fontName: String?,
    ) {
        fun span(
            start: Int,
            end: Int,
            screen: Screen,
        ) = SubtitleSpan(
            start = start,
            end = end,
            bold = bold,
            italic = italic,
            underline = underline,
            strikethrough = strikeout,
            color = color,
            backgroundColor = background,
            relativeSize = fontSize?.let { it / screen.height / DEFAULT_SUBTITLE_HEIGHT_FRACTION },
            fontFamily = fontName,
        )

        /** This style after the override tags of one `{...}` block; `\r` goes back to [base]. */
        fun apply(
            block: String,
            base: InlineStyle,
        ): InlineStyle {
            var style = this
            for (match in INLINE_TAG.findAll(block)) {
                val (name, value) = match.destructured
                val flag = value.trim().toIntOrNull()
                style =
                    when (name) {
                        "b" -> style.copy(bold = flag?.let { it == 1 || it >= BOLD_WEIGHT } ?: base.bold)
                        "i" -> style.copy(italic = flag?.let { it == 1 } ?: base.italic)
                        "u" -> style.copy(underline = flag?.let { it == 1 } ?: base.underline)
                        "s" -> style.copy(strikeout = flag?.let { it == 1 } ?: base.strikeout)
                        "c", "1c" -> style.copy(color = parseSsaColor(value) ?: base.color)
                        "fs" -> style.copy(fontSize = value.trim().toFloatOrNull()?.takeIf { it > 0f } ?: base.fontSize)
                        "fn" -> style.copy(fontName = value.trim().ifEmpty { null } ?: base.fontName)
                        "r" -> base
                        else -> style
                    }
            }
            return style
        }

        companion object {
            fun of(style: SsaStyle?) =
                InlineStyle(
                    bold = style?.bold ?: false,
                    italic = style?.italic ?: false,
                    underline = style?.underline ?: false,
                    strikeout = style?.strikeout ?: false,
                    color = style?.primaryColor,
                    background = style?.outlineColor?.takeIf { style.borderStyle == SSA_BORDER_STYLE_BOX },
                    fontSize = style?.fontSize,
                    fontName = style?.fontName,
                )
        }
    }

    /** Parses `H:MM:SS.cc` (hours optional) into milliseconds; the last field is centiseconds. */
    private fun parseTimecodeMs(value: String): Long? {
        val match = TIMECODE.matchEntire(value.trim()) ?: return null
        val (hours, minutes, seconds, centis) = match.destructured
        val h = if (hours.isEmpty()) 0L else hours.toLongOrNull() ?: return null
        val m = minutes.toLongOrNull() ?: return null
        val s = seconds.toLongOrNull() ?: return null
        val cs = centis.toLongOrNull() ?: return null
        return ((h * 60 + m) * 60 + s) * 1000 + cs * 10
    }

    /** The style of a whole cue as one span, or null when the style sets nothing we render. */
    private fun styleSpan(
        style: SsaStyle,
        length: Int,
        screen: Screen,
    ): SubtitleSpan? {
        val span =
            SubtitleSpan(
                start = 0,
                end = length,
                bold = style.bold,
                italic = style.italic,
                underline = style.underline,
                strikethrough = style.strikeout,
                color = style.primaryColor,
                // As in Media3, the outline colour fills an opaque box only with BorderStyle 3.
                backgroundColor = style.outlineColor.takeIf { style.borderStyle == SSA_BORDER_STYLE_BOX },
                relativeSize = style.fontSize?.let { it / screen.height / DEFAULT_SUBTITLE_HEIGHT_FRACTION },
                fontFamily = style.fontName,
            )
        return span.takeIf { length > 0 && it != SubtitleSpan(0, length) }
    }

    private fun layout(
        style: SsaStyle?,
        overrides: SsaOverrides,
        screen: Screen,
    ): SubtitleLayout {
        val alignment =
            when {
                overrides.alignment != SSA_ALIGNMENT_UNKNOWN -> overrides.alignment
                style != null && style.alignment != SSA_ALIGNMENT_UNKNOWN -> style.alignment
                else -> SSA_ALIGNMENT_UNKNOWN
            }
        val x = overrides.x
        val y = overrides.y
        if (alignment == SSA_ALIGNMENT_UNKNOWN && (x == null || y == null)) return SubtitleLayout.Default

        // A \pos without any alignment is anchored as ASS's default bottom-centre alignment.
        val effective = if (alignment == SSA_ALIGNMENT_UNKNOWN) DEFAULT_ALIGNMENT else alignment
        val lineAnchor =
            when ((effective - 1) / 3) {
                0 -> SubtitleLayout.Anchor.END
                1 -> SubtitleLayout.Anchor.MIDDLE
                else -> SubtitleLayout.Anchor.START
            }
        val positionAnchor =
            when ((effective - 1) % 3) {
                0 -> SubtitleLayout.Anchor.START
                1 -> SubtitleLayout.Anchor.MIDDLE
                else -> SubtitleLayout.Anchor.END
            }
        val textAlignment =
            when (positionAnchor) {
                SubtitleLayout.Anchor.START -> SubtitleLayout.TextAlignment.START
                SubtitleLayout.Anchor.MIDDLE -> SubtitleLayout.TextAlignment.CENTER
                SubtitleLayout.Anchor.END -> SubtitleLayout.TextAlignment.END
            }
        val (position, line) =
            if (x != null && y != null) {
                x / screen.width to y / screen.height
            } else {
                defaultLineOrPosition(positionAnchor) to defaultLineOrPosition(lineAnchor)
            }
        return SubtitleLayout(
            line = line,
            lineType = SubtitleLayout.LineType.FRACTION,
            lineAnchor = lineAnchor,
            position = position,
            positionAnchor = positionAnchor,
            textAlignment = textAlignment,
        )
    }

    private fun defaultLineOrPosition(anchor: SubtitleLayout.Anchor): Float =
        when (anchor) {
            SubtitleLayout.Anchor.START -> DEFAULT_MARGIN
            SubtitleLayout.Anchor.MIDDLE -> 0.5f
            SubtitleLayout.Anchor.END -> 1f - DEFAULT_MARGIN
        }
}
