/*
 * Derived from AndroidX Media3 1.10.1 `androidx.media3.extractor.text.cea.Cea608Decoder`
 * (Copyright (C) 2016 The Android Open Source Project, Apache License 2.0).
 */

// A port of Media3's format state machine: kept close to the original.
@file:Suppress("MagicNumber", "CyclomaticComplexMethod")

package dev.nucleusframework.mediaplayer.subtitle

import kotlin.math.abs

/** A caption the [Cea608Decoder] displays, before it is given a start and an end time. */
internal data class Cea608Cue(
    val text: String,
    val spans: List<SubtitleSpan>,
    val layout: SubtitleLayout,
)

/**
 * Decoder of the CEA-608 byte pairs of field 1 (CC1 or CC2), ported from Media3's
 * `Cea608Decoder`: pop-on, roll-up (2, 3 or 4 rows) and paint-on captions, preamble address
 * codes, mid-row codes (colours, italic, underline), special and extended characters, the
 * miscellaneous control codes, tab offsets, parity checks and the suppression of the second copy
 * of a doubled control code.
 *
 * The caller feeds one sample at a time: [decode] for each byte pair of the sample, then
 * [endSample]. [cues] is what is on screen after each call.
 *
 * @param channel 1 for CC1, 2 for CC2
 */
internal class Cea608Decoder(
    channel: Int = 1,
) {
    private val selectedChannel = if (channel == 2) CHANNEL_2 else CHANNEL_1
    private val cueBuilders = mutableListOf<CueBuilder>()
    private var currentCueBuilder = CueBuilder(MODE_UNKNOWN, DEFAULT_CAPTIONS_ROW_COUNT)

    /** The captions on screen. */
    var cues: List<Cea608Cue> = emptyList()
        private set

    /**
     * When roll-up or paint-on captions were last updated, for the stuck-caption timeout of
     * ANSI/CTA-608-E Annex C.9; null when no such caption is pending.
     */
    var lastCueUpdateMs: Long? = null
        private set

    private var captionMode = MODE_UNKNOWN
    private var captionRowCount = DEFAULT_CAPTIONS_ROW_COUNT
    private var isCaptionValid = false
    private var repeatableControlSet = false
    private var repeatableControlCc1 = 0
    private var repeatableControlCc2 = 0
    private var currentChannel = CHANNEL_1

    // Only the captioning service is decoded; text and XDS bytes are dropped.
    private var isInCaptionService = true
    private var captionDataProcessed = false

    init {
        resetCueBuilders()
    }

    /** Decodes one byte pair, as sent (with its parity bits). */
    fun decode(
        ccByte1: Int,
        ccByte2: Int,
    ) {
        val byte1 = ccByte1 and 0xFF
        val byte2 = ccByte2 and 0xFF
        // Strip the parity bit from each byte to get CC data.
        val cc1 = byte1 and 0x7F
        val cc2 = byte2 and 0x7F
        // Ignore padding.
        if (cc1 == 0 && cc2 == 0) return

        val previousIsCaptionValid = isCaptionValid
        isCaptionValid = hasOddParity(byte1) && hasOddParity(byte2)

        // Ignore the repeated copy of a doubled control code.
        if (isRepeatedCommand(isCaptionValid, cc1, cc2)) return

        if (!isCaptionValid) {
            if (previousIsCaptionValid) {
                // The validity flipped: captions are being turned off.
                resetCueBuilders()
                captionDataProcessed = true
            }
            return
        }

        maybeUpdateIsInCaptionService(cc1, cc2)
        if (!isInCaptionService) return
        if (!updateAndVerifyCurrentChannel(cc1)) return

        if (isCtrlCode(cc1)) {
            when {
                isSpecialNorthAmericanChar(cc1, cc2) -> currentCueBuilder.append(SPECIAL_CHARACTER_SET[cc2 and 0x0F])
                isExtendedWestEuropeanChar(cc1, cc2) -> {
                    // Remove the standard equivalent sent before the extended character.
                    currentCueBuilder.backspace()
                    currentCueBuilder.append(extendedWestEuropeanChar(cc1, cc2))
                }
                isMidrowCtrlCode(cc1, cc2) -> handleMidrowCtrl(cc2)
                isPreambleAddressCode(cc1, cc2) -> handlePreambleAddressCode(cc1, cc2)
                isTabCtrlCode(cc1, cc2) -> currentCueBuilder.tabOffset = cc2 - 0x20
                isMiscCode(cc1, cc2) -> handleMiscCode(cc2)
            }
        } else {
            // Basic North American character set.
            currentCueBuilder.append(basicChar(cc1))
            if ((cc2 and 0xE0) != 0) currentCueBuilder.append(basicChar(cc2))
        }
        captionDataProcessed = true
    }

    /** Ends a sample decoded at [timeMs]: roll-up and paint-on captions show what it drew. */
    fun endSample(timeMs: Long) {
        if (captionDataProcessed && (captionMode == MODE_ROLL_UP || captionMode == MODE_PAINT_ON)) {
            cues = displayCues()
            lastCueUpdateMs = timeMs
        }
        captionDataProcessed = false
    }

    /** Clears captions stuck on screen with no removal code (ANSI/CTA-608-E Annex C.9). */
    fun clearStuckCaptions() {
        cues = emptyList()
        lastCueUpdateMs = null
    }

    private fun updateAndVerifyCurrentChannel(cc1: Int): Boolean {
        if (isCtrlCode(cc1)) currentChannel = (cc1 shr 3) and 0x1
        return currentChannel == selectedChannel
    }

    private fun isRepeatedCommand(
        captionValid: Boolean,
        cc1: Int,
        cc2: Int,
    ): Boolean {
        // Control codes are sent twice in a row; the second copy is dropped.
        if (captionValid && isRepeatable(cc1)) {
            if (repeatableControlSet && repeatableControlCc1 == cc1 && repeatableControlCc2 == cc2) {
                repeatableControlSet = false
                return true
            }
            repeatableControlSet = true
            repeatableControlCc1 = cc1
            repeatableControlCc2 = cc2
        } else {
            repeatableControlSet = false
        }
        return false
    }

    private fun handleMidrowCtrl(cc2: Int) {
        // A mid-row code advances the cursor. cc2 - 0|0|1|0|STYLE|U
        currentCueBuilder.append(' ')
        val underline = (cc2 and 0x01) == 0x01
        currentCueBuilder.setStyle((cc2 shr 1) and 0x07, underline)
    }

    private fun handlePreambleAddressCode(
        cc1: Int,
        cc2: Int,
    ) {
        // cc1 - 0|0|0|1|C|E|ROW
        var row = ROW_INDICES[cc1 and 0x07]
        // cc2 - 0|1|N|ATTRBTE|U, N being the next-row-down toggle.
        if ((cc2 and 0x20) != 0) row++

        if (row != currentCueBuilder.row) {
            if (captionMode != MODE_ROLL_UP && !currentCueBuilder.isEmpty()) {
                currentCueBuilder = CueBuilder(captionMode, captionRowCount)
                cueBuilders += currentCueBuilder
            }
            currentCueBuilder.row = row
        }

        // cc2 - 0|1|N|0|STYLE|U or 0|1|N|1|CURSR|U
        val isCursor = (cc2 and 0x10) == 0x10
        val underline = (cc2 and 0x01) == 0x01
        val cursorOrStyle = (cc2 shr 1) and 0x07
        // A cursor code still updates the underline bit.
        currentCueBuilder.setStyle(if (isCursor) STYLE_UNCHANGED else cursorOrStyle, underline)
        if (isCursor) currentCueBuilder.indent = COLUMN_INDICES[cursorOrStyle]
    }

    private fun handleMiscCode(cc2: Int) {
        when (cc2) {
            CTRL_ROLL_UP_CAPTIONS_2_ROWS -> return setRollUp(2)
            CTRL_ROLL_UP_CAPTIONS_3_ROWS -> return setRollUp(3)
            CTRL_ROLL_UP_CAPTIONS_4_ROWS -> return setRollUp(4)
            CTRL_RESUME_CAPTION_LOADING -> return setCaptionMode(MODE_POP_ON)
            CTRL_RESUME_DIRECT_CAPTIONING -> return setCaptionMode(MODE_PAINT_ON)
        }
        if (captionMode == MODE_UNKNOWN) return

        when (cc2) {
            CTRL_ERASE_DISPLAYED_MEMORY -> {
                cues = emptyList()
                lastCueUpdateMs = null
                if (captionMode == MODE_ROLL_UP || captionMode == MODE_PAINT_ON) resetCueBuilders()
            }
            CTRL_ERASE_NON_DISPLAYED_MEMORY -> resetCueBuilders()
            CTRL_END_OF_CAPTION -> {
                cues = displayCues()
                // Unlike Media3, a pop-on caption never inherits the stuck-caption timeout of
                // earlier roll-up or paint-on captions.
                lastCueUpdateMs = null
                resetCueBuilders()
            }
            CTRL_CARRIAGE_RETURN ->
                // Only roll-up captions roll, and only when there is something to roll.
                if (captionMode == MODE_ROLL_UP && !currentCueBuilder.isEmpty()) currentCueBuilder.rollUp()
            CTRL_BACKSPACE -> currentCueBuilder.backspace()
            // The cursor is always at the end of the row here, so there is nothing after it to
            // delete (Media3 leaves this code unimplemented too).
            CTRL_DELETE_TO_END_OF_ROW -> Unit
        }
    }

    private fun setRollUp(rowCount: Int) {
        setCaptionMode(MODE_ROLL_UP)
        captionRowCount = rowCount
        currentCueBuilder.captionRowCount = rowCount
    }

    private fun displayCues(): List<Cea608Cue> {
        // CEA-608 has no middle or end alignment, but content fakes it with whitespace. Every cue
        // gets the same anchor: start is preferred, then middle, then end.
        val built = cueBuilders.map { it.build(forcedPositionAnchor = null) }
        val positionAnchor =
            built
                .filterNotNull()
                .minOfOrNull { it.layout.positionAnchor.ordinal }
                ?.let { SubtitleLayout.Anchor.entries[it] }
                ?: return emptyList()
        return cueBuilders.indices.mapNotNull { i ->
            val cue = built[i] ?: return@mapNotNull null
            if (cue.layout.positionAnchor == positionAnchor) cue else cueBuilders[i].build(positionAnchor)
        }
    }

    private fun setCaptionMode(mode: Int) {
        if (captionMode == mode) return
        val oldMode = captionMode
        captionMode = mode

        if (mode == MODE_PAINT_ON) {
            // Switching to paint-on only selects the mode.
            cueBuilders.forEach { it.captionMode = mode }
            return
        }

        // Clear the working memory, and the screen when leaving paint-on or entering roll-up.
        resetCueBuilders()
        if (oldMode == MODE_PAINT_ON || mode == MODE_ROLL_UP || mode == MODE_UNKNOWN) {
            cues = emptyList()
            lastCueUpdateMs = null
        }
    }

    private fun resetCueBuilders() {
        currentCueBuilder.reset(captionMode)
        cueBuilders.clear()
        cueBuilders += currentCueBuilder
    }

    private fun maybeUpdateIsInCaptionService(
        cc1: Int,
        cc2: Int,
    ) {
        if (cc1 in 0x01..0x0F) {
            // XDS control code.
            isInCaptionService = false
        } else if ((cc1 and 0xF6) == 0x14) {
            when (cc2) {
                CTRL_TEXT_RESTART, CTRL_RESUME_TEXT_DISPLAY -> isInCaptionService = false
                CTRL_END_OF_CAPTION,
                CTRL_RESUME_CAPTION_LOADING,
                CTRL_RESUME_DIRECT_CAPTIONING,
                CTRL_ROLL_UP_CAPTIONS_2_ROWS,
                CTRL_ROLL_UP_CAPTIONS_3_ROWS,
                CTRL_ROLL_UP_CAPTIONS_4_ROWS,
                -> isInCaptionService = true
            }
        }
    }

    /** The memory of one caption row (or of the rows of a roll-up caption). */
    private class CueBuilder(
        var captionMode: Int,
        var captionRowCount: Int,
    ) {
        private val cueStyles = mutableListOf<CueStyle>()
        private val rolledUpCaptions = mutableListOf<StyledLine>()
        private val captionStringBuilder = StringBuilder()

        var row = BASE_ROW
        var indent = 0
        var tabOffset = 0

        fun reset(mode: Int) {
            captionMode = mode
            cueStyles.clear()
            rolledUpCaptions.clear()
            captionStringBuilder.clear()
            row = BASE_ROW
            indent = 0
            tabOffset = 0
        }

        fun isEmpty(): Boolean = cueStyles.isEmpty() && rolledUpCaptions.isEmpty() && captionStringBuilder.isEmpty()

        fun setStyle(
            style: Int,
            underline: Boolean,
        ) {
            cueStyles += CueStyle(style, underline, captionStringBuilder.length)
        }

        fun backspace() {
            val length = captionStringBuilder.length
            if (length == 0) return
            captionStringBuilder.deleteAt(length - 1)
            // Styles that started at the removed end move back with it.
            for (i in cueStyles.indices.reversed()) {
                val style = cueStyles[i]
                if (style.start != length) break
                style.start--
            }
        }

        fun append(char: Char) {
            // A row holds at most 32 characters.
            if (captionStringBuilder.length < SCREEN_CHARWIDTH) captionStringBuilder.append(char)
        }

        fun rollUp() {
            rolledUpCaptions += buildCurrentLine()
            captionStringBuilder.clear()
            cueStyles.clear()
            val numRows = minOf(captionRowCount, row)
            while (rolledUpCaptions.size >= numRows && rolledUpCaptions.isNotEmpty()) {
                rolledUpCaptions.removeAt(0)
            }
        }

        fun build(forcedPositionAnchor: SubtitleLayout.Anchor?): Cea608Cue? {
            val text = StringBuilder()
            val spans = mutableListOf<SubtitleSpan>()
            // Rolled-up rows first, one per line, then the current row.
            for (line in rolledUpCaptions) {
                line.appendTo(text, spans)
                text.append('\n')
            }
            buildCurrentLine().appendTo(text, spans)
            if (text.isEmpty()) return null

            // Empty columns before the text, in [0, 31], and after it.
            val startPadding = indent + tabOffset
            val endPadding = SCREEN_CHARWIDTH - startPadding - text.length
            val startEndPaddingDelta = startPadding - endPadding
            val positionAnchor =
                when {
                    forcedPositionAnchor != null -> forcedPositionAnchor
                    // Roughly centred pop-on captions, and those wider than the row, are centred.
                    captionMode == MODE_POP_ON && (abs(startEndPaddingDelta) < 3 || endPadding < 0) ->
                        SubtitleLayout.Anchor.MIDDLE
                    // Pop-on captions with less padding after than before are end aligned.
                    captionMode == MODE_POP_ON && startEndPaddingDelta > 0 -> SubtitleLayout.Anchor.END
                    else -> SubtitleLayout.Anchor.START
                }
            // Start and end positions are squeezed into the 10 %-90 % safe area.
            val position =
                when (positionAnchor) {
                    SubtitleLayout.Anchor.MIDDLE -> 0.5f
                    SubtitleLayout.Anchor.END ->
                        (SCREEN_CHARWIDTH - endPadding).toFloat() / SCREEN_CHARWIDTH * 0.8f + 0.1f
                    SubtitleLayout.Anchor.START -> startPadding.toFloat() / SCREEN_CHARWIDTH * 0.8f + 0.1f
                }

            // Rows are in [1, 15]; line numbers count from 0 at the top and -1 at the bottom.
            val line =
                if (row > BASE_ROW / 2) {
                    // -1 as bottom lines start at -1, -1 more for a blank safe-area row.
                    row - BASE_ROW - 2
                } else if (captionMode == MODE_ROLL_UP) {
                    // The row of a roll-up caption places its bottom line.
                    row - (captionRowCount - 1)
                } else {
                    // Line 0 stays blank as the safe area, so row 1 is line 1.
                    row
                }

            return Cea608Cue(
                text = text.toString(),
                spans = spans,
                layout =
                    SubtitleLayout(
                        line = line.toFloat(),
                        lineType = SubtitleLayout.LineType.NUMBER,
                        position = position,
                        positionAnchor = positionAnchor,
                        textAlignment = SubtitleLayout.TextAlignment.START,
                    ),
            )
        }

        private fun buildCurrentLine(): StyledLine {
            val length = captionStringBuilder.length
            val spans = mutableListOf<SubtitleSpan>()

            var underlineStart = -1
            var italicStart = -1
            var colorStart = 0
            var color = WHITE
            var nextItalic = false
            var nextColor = WHITE

            for (i in cueStyles.indices) {
                val cueStyle = cueStyles[i]
                val underline = cueStyle.underline
                val style = cueStyle.style
                if (style != STYLE_UNCHANGED) {
                    // A colour clears italic; italic leaves the colour unchanged.
                    nextItalic = style == STYLE_ITALICS
                    if (style != STYLE_ITALICS) nextColor = STYLE_COLORS[style]
                }

                val position = cueStyle.start
                val nextPosition = if (i + 1 < cueStyles.size) cueStyles[i + 1].start else length
                // More styles at this position: only the last one counts.
                if (position == nextPosition) continue

                if (underlineStart != -1 && !underline) {
                    spans += SubtitleSpan(underlineStart, position, underline = true)
                    underlineStart = -1
                } else if (underlineStart == -1 && underline) {
                    underlineStart = position
                }
                if (italicStart != -1 && !nextItalic) {
                    spans += SubtitleSpan(italicStart, position, italic = true)
                    italicStart = -1
                } else if (italicStart == -1 && nextItalic) {
                    italicStart = position
                }
                if (nextColor != color) {
                    addColorSpan(spans, colorStart, position, color)
                    color = nextColor
                    colorStart = position
                }
            }

            if (underlineStart != -1 && underlineStart != length) {
                spans += SubtitleSpan(underlineStart, length, underline = true)
            }
            if (italicStart != -1 && italicStart != length) {
                spans += SubtitleSpan(italicStart, length, italic = true)
            }
            if (colorStart != length) addColorSpan(spans, colorStart, length, color)
            return StyledLine(captionStringBuilder.toString(), spans)
        }

        private fun addColorSpan(
            spans: MutableList<SubtitleSpan>,
            start: Int,
            end: Int,
            color: Int,
        ) {
            // White is the default colour: no span.
            if (color != WHITE && end > start) spans += SubtitleSpan(start, end, color = color)
        }
    }

    private class CueStyle(
        val style: Int,
        val underline: Boolean,
        var start: Int,
    )

    /** One row of text and its spans, relative to the row. */
    private class StyledLine(
        val text: String,
        val spans: List<SubtitleSpan>,
    ) {
        fun appendTo(
            target: StringBuilder,
            targetSpans: MutableList<SubtitleSpan>,
        ) {
            val offset = target.length
            target.append(text)
            spans.mapTo(targetSpans) { it.copy(start = it.start + offset, end = it.end + offset) }
        }
    }

    private companion object {
        const val CHANNEL_1 = 0
        const val CHANNEL_2 = 1

        const val MODE_UNKNOWN = 0
        const val MODE_ROLL_UP = 1
        const val MODE_POP_ON = 2
        const val MODE_PAINT_ON = 3

        // 608 captions are a 15 row by 32 column grid.
        const val SCREEN_CHARWIDTH = 32
        const val BASE_ROW = 15

        // The number of rows shown by roll-up captions until a roll-up code says otherwise.
        const val DEFAULT_CAPTIONS_ROW_COUNT = 4

        const val STYLE_ITALICS = 0x07
        const val STYLE_UNCHANGED = 0x08

        const val CTRL_RESUME_CAPTION_LOADING = 0x20
        const val CTRL_BACKSPACE = 0x21
        const val CTRL_DELETE_TO_END_OF_ROW = 0x24
        const val CTRL_ROLL_UP_CAPTIONS_2_ROWS = 0x25
        const val CTRL_ROLL_UP_CAPTIONS_3_ROWS = 0x26
        const val CTRL_ROLL_UP_CAPTIONS_4_ROWS = 0x27
        const val CTRL_RESUME_DIRECT_CAPTIONING = 0x29
        const val CTRL_TEXT_RESTART = 0x2A
        const val CTRL_RESUME_TEXT_DISPLAY = 0x2B
        const val CTRL_ERASE_DISPLAYED_MEMORY = 0x2C
        const val CTRL_CARRIAGE_RETURN = 0x2D
        const val CTRL_ERASE_NON_DISPLAYED_MEMORY = 0x2E
        const val CTRL_END_OF_CAPTION = 0x2F

        const val WHITE = -0x1 // 0xFFFFFFFF
        val STYLE_COLORS =
            intArrayOf(
                WHITE,
                0xFF00FF00.toInt(), // green
                0xFF0000FF.toInt(), // blue
                0xFF00FFFF.toInt(), // cyan
                0xFFFF0000.toInt(), // red
                0xFFFFFF00.toInt(), // yellow
                0xFFFF00FF.toInt(), // magenta
            )

        val ROW_INDICES = intArrayOf(11, 1, 3, 12, 14, 5, 7, 9)
        val COLUMN_INDICES = intArrayOf(0, 4, 8, 12, 16, 20, 24, 28)

        // Basic North American character set, mostly ASCII, indexed by (char - 0x20).
        val BASIC_CHARACTER_SET: CharArray =
            CharArray(0x60) { (it + 0x20).toChar() }.also {
                it[0x2A - 0x20] = 'á'
                it[0x5C - 0x20] = 'é'
                it[0x5E - 0x20] = 'í'
                it[0x5F - 0x20] = 'ó'
                it[0x60 - 0x20] = 'ú'
                it[0x7B - 0x20] = 'ç'
                it[0x7C - 0x20] = '÷'
                it[0x7D - 0x20] = 'Ñ'
                it[0x7E - 0x20] = 'ñ'
                it[0x7F - 0x20] = '■' // Black square
            }

        // Special North American characters, 0x30 to 0x3F. 0x39 is the transparent space.
        val SPECIAL_CHARACTER_SET: CharArray =
            charArrayOf(
                '®',
                '°',
                '½',
                '¿',
                '™',
                '¢',
                '£',
                '♪',
                'à',
                ' ',
                'è',
                'â',
                'ê',
                'î',
                'ô',
                'û',
            )

        // Extended Spanish / miscellaneous then French characters.
        val SPECIAL_ES_FR_CHARACTER_SET: CharArray =
            charArrayOf(
                'Á',
                'É',
                'Ó',
                'Ú',
                'Ü',
                'ü',
                '‘',
                '¡',
                '*',
                '\'',
                '—',
                '©',
                '℠',
                '•',
                '“',
                '”',
                'À',
                'Â',
                'Ç',
                'È',
                'Ê',
                'Ë',
                'ë',
                'Î',
                'Ï',
                'ï',
                'Ô',
                'Ù',
                'ù',
                'Û',
                '«',
                '»',
            )

        // Extended Portuguese then German / Danish characters.
        val SPECIAL_PT_DE_CHARACTER_SET: CharArray =
            charArrayOf(
                'Ã',
                'ã',
                'Í',
                'Ì',
                'ì',
                'Ò',
                'ò',
                'Õ',
                'õ',
                '{',
                '}',
                '\\',
                '^',
                '_',
                '|',
                '~',
                'Ä',
                'ä',
                'Ö',
                'ö',
                'ß',
                '¥',
                '¤',
                '│',
                'Å',
                'å',
                'Ø',
                'ø',
                '┌',
                '┐',
                '└',
                '┘',
            )

        fun hasOddParity(byte: Int): Boolean = byte.countOneBits() % 2 == 1

        fun basicChar(cc: Int): Char = BASIC_CHARACTER_SET[(cc and 0x7F) - 0x20]

        // cc1 - 0|0|0|1|C|0|0|1, cc2 - 0|0|1|1|X|X|X|X
        fun isSpecialNorthAmericanChar(
            cc1: Int,
            cc2: Int,
        ): Boolean = (cc1 and 0xF7) == 0x11 && (cc2 and 0xF0) == 0x30

        // cc1 - 0|0|0|1|C|0|1|S, cc2 - 0|0|1|X|X|X|X|X
        fun isExtendedWestEuropeanChar(
            cc1: Int,
            cc2: Int,
        ): Boolean = (cc1 and 0xF6) == 0x12 && (cc2 and 0xE0) == 0x20

        fun extendedWestEuropeanChar(
            cc1: Int,
            cc2: Int,
        ): Char =
            if ((cc1 and 0x01) == 0) {
                SPECIAL_ES_FR_CHARACTER_SET[cc2 and 0x1F]
            } else {
                SPECIAL_PT_DE_CHARACTER_SET[cc2 and 0x1F]
            }

        // cc1 - 0|0|0|X|X|X|X|X
        fun isCtrlCode(cc1: Int): Boolean = (cc1 and 0xE0) == 0

        // cc1 - 0|0|0|1|C|0|0|1, cc2 - 0|0|1|0|X|X|X|X
        fun isMidrowCtrlCode(
            cc1: Int,
            cc2: Int,
        ): Boolean = (cc1 and 0xF7) == 0x11 && (cc2 and 0xF0) == 0x20

        // cc1 - 0|0|0|1|C|X|X|X, cc2 - 0|1|X|X|X|X|X|X
        fun isPreambleAddressCode(
            cc1: Int,
            cc2: Int,
        ): Boolean = (cc1 and 0xF0) == 0x10 && (cc2 and 0xC0) == 0x40

        // cc1 - 0|0|0|1|C|1|1|1, cc2 - 0x21 to 0x23
        fun isTabCtrlCode(
            cc1: Int,
            cc2: Int,
        ): Boolean = (cc1 and 0xF7) == 0x17 && cc2 in 0x21..0x23

        // cc1 - 0|0|0|1|C|1|0|F, cc2 - 0|0|1|0|X|X|X|X
        fun isMiscCode(
            cc1: Int,
            cc2: Int,
        ): Boolean = (cc1 and 0xF6) == 0x14 && (cc2 and 0xF0) == 0x20

        // cc1 - 0|0|0|1|X|X|X|X
        fun isRepeatable(cc1: Int): Boolean = (cc1 and 0xF0) == 0x10
    }
}
