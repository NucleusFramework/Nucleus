/*
 * Derived from Media3's SsaStyle and SsaDialogueFormat (androidx.media3.extractor.text.ssa,
 * Media3 1.10.1), Copyright (C) 2019 The Android Open Source Project, Apache License 2.0.
 */

// A port of Media3's format state machine: kept close to the original.
@file:Suppress("MagicNumber")

package dev.nucleusframework.mediaplayer.subtitle

/** SSA/ASS alignments follow the numeric keypad: 1-3 bottom, 4-6 middle, 7-9 top. */
internal const val SSA_ALIGNMENT_UNKNOWN: Int = -1

/** The `BorderStyle` value drawing an opaque box (in OutlineColour) behind the text. */
internal const val SSA_BORDER_STYLE_BOX: Int = 3

/** A `Style:` line of the `[V4+ Styles]` (or `[V4 Styles]`) section. */
internal data class SsaStyle(
    val name: String,
    val alignment: Int,
    val primaryColor: Int?,
    val outlineColor: Int?,
    val fontName: String?,
    val fontSize: Float?,
    val bold: Boolean,
    val italic: Boolean,
    val underline: Boolean,
    val strikeout: Boolean,
    val borderStyle: Int?,
) {
    internal companion object {
        private const val STYLE_LINE_PREFIX = "Style:"

        /**
         * Parses a `Style:` line against [format], or returns null when it is malformed.
         * [legacyAlignment] reads `Alignment` as SSA v4 values (`[V4 Styles]`) instead of keypad.
         */
        fun fromStyleLine(
            styleLine: String,
            format: SsaStyleFormat,
            legacyAlignment: Boolean,
        ): SsaStyle? {
            if (!styleLine.startsWith(STYLE_LINE_PREFIX)) return null
            val values = styleLine.substring(STYLE_LINE_PREFIX.length).split(',')
            if (values.size != format.length) return null

            fun value(index: Int): String? = if (index >= 0) values[index].trim() else null

            val name = value(format.nameIndex) ?: return null
            val alignment =
                value(format.alignmentIndex)?.let {
                    if (legacyAlignment) parseSsaLegacyAlignment(it) else parseSsaAlignment(it)
                } ?: SSA_ALIGNMENT_UNKNOWN
            return SsaStyle(
                name = name,
                alignment = alignment,
                primaryColor = value(format.primaryColorIndex)?.let(::parseSsaColor),
                outlineColor = value(format.outlineColorIndex)?.let(::parseSsaColor),
                fontName = value(format.fontNameIndex)?.takeIf { it.isNotEmpty() },
                fontSize = value(format.fontSizeIndex)?.toFloatOrNull()?.takeIf { it > 0f },
                bold = value(format.boldIndex)?.let(::parseBooleanValue) ?: false,
                italic = value(format.italicIndex)?.let(::parseBooleanValue) ?: false,
                underline = value(format.underlineIndex)?.let(::parseBooleanValue) ?: false,
                strikeout = value(format.strikeoutIndex)?.let(::parseBooleanValue) ?: false,
                borderStyle = value(format.borderStyleIndex)?.toIntOrNull(),
            )
        }

        private fun parseBooleanValue(value: String): Boolean {
            val parsed = value.toIntOrNull()
            return parsed == 1 || parsed == -1
        }
    }
}

/** Column indices of a `Format:` line of the styles section. */
internal data class SsaStyleFormat(
    val nameIndex: Int,
    val alignmentIndex: Int,
    val primaryColorIndex: Int,
    val outlineColorIndex: Int,
    val fontNameIndex: Int,
    val fontSizeIndex: Int,
    val boldIndex: Int,
    val italicIndex: Int,
    val underlineIndex: Int,
    val strikeoutIndex: Int,
    val borderStyleIndex: Int,
    val length: Int,
) {
    internal companion object {
        /** Parses a `Format:` line, or returns null when it has no `Name` column. */
        fun fromFormatLine(formatLine: String): SsaStyleFormat? {
            val keys = formatLine.substringAfter(':').split(',').map { it.trim().lowercase() }
            val nameIndex = keys.indexOf("name")
            if (nameIndex < 0) return null
            return SsaStyleFormat(
                nameIndex = nameIndex,
                alignmentIndex = keys.indexOf("alignment"),
                primaryColorIndex = keys.indexOf("primarycolour"),
                outlineColorIndex = keys.indexOf("outlinecolour"),
                fontNameIndex = keys.indexOf("fontname"),
                fontSizeIndex = keys.indexOf("fontsize"),
                boldIndex = keys.indexOf("bold"),
                italicIndex = keys.indexOf("italic"),
                underlineIndex = keys.indexOf("underline"),
                strikeoutIndex = keys.indexOf("strikeout"),
                borderStyleIndex = keys.indexOf("borderstyle"),
                length = keys.size,
            )
        }
    }
}

/** Column indices of a `Format:` line of the `[Events]` section. */
internal data class SsaDialogueFormat(
    val layerIndex: Int,
    val startTimeIndex: Int,
    val endTimeIndex: Int,
    val styleIndex: Int,
    val textIndex: Int,
    val length: Int,
) {
    internal companion object {
        /** Parses a `Format:` line, or returns null without `Start`, `End` and `Text` columns. */
        fun fromFormatLine(formatLine: String): SsaDialogueFormat? {
            val keys = formatLine.substringAfter(':').split(',').map { it.trim().lowercase() }
            val format =
                SsaDialogueFormat(
                    layerIndex = keys.indexOf("layer"),
                    startTimeIndex = keys.indexOf("start"),
                    endTimeIndex = keys.indexOf("end"),
                    styleIndex = keys.indexOf("style"),
                    textIndex = keys.indexOf("text"),
                    length = keys.size,
                )
            return format.takeIf { it.startTimeIndex >= 0 && it.endTimeIndex >= 0 && it.textIndex >= 0 }
        }
    }
}

/** Placement overrides read from the `{...}` blocks of a dialogue text. */
internal data class SsaOverrides(
    val alignment: Int,
    val x: Float?,
    val y: Float?,
) {
    internal companion object {
        /** Matches `{foo}` and captures `foo`. */
        private val BRACES = Regex("""\{([^}]*)\}""")

        private const val DECIMAL = """\s*(-?\d+(?:\.\d+)?)\s*"""

        /** Matches `\pos(x,y)`. */
        private val POSITION = Regex("""\\pos\($DECIMAL,$DECIMAL\)""")

        /** Matches `\move(x1,y1,x2,y2[,t1,t2])`; groups 3 and 4 are the end position. */
        private val MOVE =
            Regex("""\\move\($DECIMAL,$DECIMAL,$DECIMAL,$DECIMAL(?:,$DECIMAL,$DECIMAL)?\)""")

        /** Matches the ASS `\anN` override. */
        private val ALIGNMENT = Regex("""\\an(\d+)""")

        /** Matches the legacy SSA `\aN` override (never `\an`, as `n` is not a digit). */
        private val LEGACY_ALIGNMENT = Regex("""\\a(\d+)""")

        /** Reads the last `\pos` / `\move` and `\an` / `\a` of [text], as Media3 does. */
        fun parseFromDialogue(text: String): SsaOverrides {
            var alignment = SSA_ALIGNMENT_UNKNOWN
            var x: Float? = null
            var y: Float? = null
            for (block in BRACES.findAll(text)) {
                val contents = block.groupValues[1]
                val position = POSITION.find(contents)
                val move = if (position == null) MOVE.find(contents) else null
                val px = position?.groupValues?.get(1) ?: move?.groupValues?.get(3)
                val py = position?.groupValues?.get(2) ?: move?.groupValues?.get(4)
                val fx = px?.toFloatOrNull()
                val fy = py?.toFloatOrNull()
                if (fx != null && fy != null) {
                    x = fx
                    y = fy
                }
                val parsedAlignment =
                    ALIGNMENT.find(contents)?.let { parseSsaAlignment(it.groupValues[1]) }
                        ?: LEGACY_ALIGNMENT.find(contents)?.let { parseSsaLegacyAlignment(it.groupValues[1]) }
                        ?: SSA_ALIGNMENT_UNKNOWN
                if (parsedAlignment != SSA_ALIGNMENT_UNKNOWN) alignment = parsedAlignment
            }
            return SsaOverrides(alignment, x, y)
        }

        /** Removes every `{...}` block of [text]. */
        fun stripStyleOverrides(text: String): String = BRACES.replace(text, "")
    }
}

/** Parses a keypad alignment (1-9), or [SSA_ALIGNMENT_UNKNOWN]. */
internal fun parseSsaAlignment(value: String): Int {
    val alignment = value.trim().toIntOrNull() ?: return SSA_ALIGNMENT_UNKNOWN
    return if (alignment in 1..9) alignment else SSA_ALIGNMENT_UNKNOWN
}

/**
 * Parses a legacy SSA v4 alignment (1-3 bottom, +4 top, +8 middle) into its keypad value, or
 * [SSA_ALIGNMENT_UNKNOWN].
 */
internal fun parseSsaLegacyAlignment(value: String): Int {
    val legacy = value.trim().toIntOrNull() ?: return SSA_ALIGNMENT_UNKNOWN
    val column = legacy and 3
    if (column == 0 || legacy !in 1..11) return SSA_ALIGNMENT_UNKNOWN
    return when {
        (legacy and 4) != 0 -> column + 6
        (legacy and 8) != 0 -> column + 3
        else -> column
    }
}

/**
 * Parses an SSA colour, `&HAABBGGRR` in hex (a trailing `&` tolerated) or the same bytes in
 * decimal, into ARGB. SSA alpha is inverted (`00` is opaque), so it is flipped.
 */
internal fun parseSsaColor(expression: String): Int? {
    val trimmed = expression.trim()
    val parsed =
        if (trimmed.startsWith("&H", ignoreCase = true)) {
            trimmed.substring(2).trimEnd('&').toLongOrNull(16)
        } else {
            trimmed.toLongOrNull()
        }
    val abgr = parsed ?: return null
    if (abgr > 0xFFFFFFFFL) return null
    val a = ((abgr shr 24) and 0xFF).toInt() xor 0xFF
    val b = ((abgr shr 16) and 0xFF).toInt()
    val g = ((abgr shr 8) and 0xFF).toInt()
    val r = (abgr and 0xFF).toInt()
    return (a shl 24) or (r shl 16) or (g shl 8) or b
}
