/*
 * Derived from AndroidX Media3 1.10.1 `androidx.media3.extractor.text.cea.Cea708Decoder`
 * (Copyright (C) 2016 The Android Open Source Project, Apache License 2.0).
 */

// A port of Media3's format state machine: kept close to the original.
@file:Suppress(
    "MagicNumber",
    "CyclomaticComplexMethod",
    "LongMethod",
    "TooManyFunctions",
    "LongParameterList",
    "NestedBlockDepth",
    "LoopWithTooManyJumpStatements",
)

package dev.nucleusframework.mediaplayer.subtitle

/** A caption window the [Cea708Decoder] displays, before it is given a start and an end time. */
internal data class Cea708Cue(
    val text: String,
    val spans: List<SubtitleSpan>,
    val layout: SubtitleLayout,
) {
    /** This caption shown from [startTime] to [endTime], in milliseconds. */
    fun toSubtitleCue(
        startTime: Long,
        endTime: Long,
    ): SubtitleCue = SubtitleCue(startTime, endTime, text, spans, layout, null)
}

/**
 * Decoder of CEA-708 (DTVCC) captions, ported from Media3's `Cea708Decoder`: DTVCC packet
 * reassembly with sequence-number checks, service block selection (standard and extended
 * headers), the eight caption windows (define, set current, clear, display, hide, toggle, delete,
 * reset), window attributes (fill colour, justification), pen attributes (italic, underline), pen
 * colours (foreground and background), pen location (as a new line), the predefined window and
 * pen styles, and the G0, G1, G2 and G3 character sets.
 *
 * The caller feeds the `cc_data` triplets of each sample with [decode]: only `cc_type` 2 and 3
 * (DTVCC packet data and start) are read, CEA-608 triplets are ignored. [cues] is what is on
 * screen after each call, least important window first, so later cues draw on top.
 *
 * @param serviceNumber The caption service to decode, 1 (the primary language) by default
 */
internal class Cea708Decoder(
    serviceNumber: Int = 1,
) {
    private val selectedServiceNumber = serviceNumber
    private val windows = Array(NUM_WINDOWS) { CueInfoBuilder() }
    private val packetReader = BitReader()

    private var currentCueInfoBuilder = windows[0]
    private var currentDtvCcPacket: DtvCcPacket? = null
    private var previousSequenceNumber = UNSET
    private var currentTimeMs = 0L

    /** The captions on screen. */
    var cues: List<Cea708Cue> = emptyList()
        private set

    /** The time of the sample that last changed [cues], or null when they never changed. */
    var cuesUpdateMs: Long? = null
        private set

    /** Decodes the `cc_data` triplets of a sample decoded at [timeMs]: `cc_count` times 3 bytes. */
    fun decode(
        ccData: ByteArray,
        timeMs: Long,
    ) {
        var i = 0
        while (ccData.size - i >= 3) {
            decode(ccData[i].toInt(), ccData[i + 1].toInt(), ccData[i + 2].toInt(), timeMs)
            i += 3
        }
    }

    /**
     * Decodes one `cc_data` triplet of a sample decoded at [timeMs].
     *
     * @param ccHeader The first byte: marker bits, `cc_valid` and `cc_type`
     * @param ccData1 `cc_data_1`
     * @param ccData2 `cc_data_2`
     */
    fun decode(
        ccHeader: Int,
        ccData1: Int,
        ccData2: Int,
        timeMs: Long,
    ) {
        currentTimeMs = timeMs
        val ccTypeAndValid = ccHeader and 0x07
        val ccType = ccTypeAndValid and (DTVCC_PACKET_DATA or DTVCC_PACKET_START)
        val ccValid = (ccTypeAndValid and CC_VALID_FLAG) == CC_VALID_FLAG
        val data1 = ccData1 and 0xFF
        val data2 = ccData2 and 0xFF

        // Ignore any non-CEA-708 data, and invalid byte pairs.
        if (ccType != DTVCC_PACKET_DATA && ccType != DTVCC_PACKET_START) return
        if (!ccValid) return

        val packet: DtvCcPacket
        if (ccType == DTVCC_PACKET_START) {
            finalizeCurrentPacket()

            val sequenceNumber = (data1 and 0xC0) shr 6
            if (previousSequenceNumber != UNSET && sequenceNumber != (previousSequenceNumber + 1) % 4) {
                // A packet was lost: what the windows hold can no longer be trusted.
                resetCueBuilders()
            }
            previousSequenceNumber = sequenceNumber

            // A size of 0 means 64 (127 bytes of data).
            val packetSize = (data1 and 0x3F).takeIf { it != 0 } ?: 64
            packet = DtvCcPacket(packetSize)
            packet.add(data2)
            currentDtvCcPacket = packet
        } else {
            // A data pair with no packet start before it is dropped.
            packet = currentDtvCcPacket ?: return
            packet.add(data1)
            packet.add(data2)
        }

        if (packet.isComplete) finalizeCurrentPacket()
    }

    /** Forgets every window, the packet being received and the captions on screen. */
    fun flush() {
        setCues(emptyList())
        currentCueInfoBuilder = windows[0]
        resetCueBuilders()
        currentDtvCcPacket = null
        previousSequenceNumber = UNSET
    }

    private fun finalizeCurrentPacket() {
        val packet = currentDtvCcPacket ?: return
        // A packet cut short by the next packet start may have lost a byte pair; what was
        // received is still processed.
        processPacket(packet)
        currentDtvCcPacket = null
    }

    private fun processPacket(packet: DtvCcPacket) {
        // The cues are updated on a C0 ETX command, any C1 command, or any text added to the
        // buffer (CEA-708-B 8.10.4).
        var cuesNeedUpdate = false

        // A packet can carry service blocks of several services (language tracks): each one is
        // read in turn until a null service block or the end of the packet.
        val reader = packetReader
        reader.reset(packet.data, packet.currentIndex)
        while (reader.bitsLeft() > 0) {
            // Standard service block header (CEA-708-B 6.2.1).
            var serviceNumber = reader.readBits(3)
            val blockSize = reader.readBits(5)
            if (serviceNumber == 7) {
                // Extended service block header (CEA-708-B 6.2.2).
                reader.skipBits(2)
                serviceNumber = reader.readBits(6)
            }

            // Null service block header (CEA-708-B 6.2.3).
            if (blockSize == 0) break

            if (serviceNumber != selectedServiceNumber) {
                reader.skipBytes(blockSize)
                continue
            }

            // Only this service block: more data may follow, for other services.
            val endBlockPosition = reader.position + blockSize * 8
            while (reader.position < endBlockPosition) {
                var command = reader.readBits(8)
                if (command != COMMAND_EXT1) {
                    when {
                        // The ETX command updates the cues itself.
                        command <= GROUP_C0_END -> handleC0Command(command)
                        command <= GROUP_G0_END -> {
                            handleG0Character(command)
                            cuesNeedUpdate = true
                        }
                        command <= GROUP_C1_END -> {
                            handleC1Command(command)
                            cuesNeedUpdate = true
                        }
                        else -> {
                            // G1: ISO 8859-1, the same code points in Unicode.
                            currentCueInfoBuilder.append(command.toChar())
                            cuesNeedUpdate = true
                        }
                    }
                } else {
                    command = reader.readBits(8)
                    when {
                        command <= GROUP_C2_END -> handleC2Command(command)
                        command <= GROUP_G2_END -> {
                            handleG2Character(command)
                            cuesNeedUpdate = true
                        }
                        command <= GROUP_C3_END -> handleC3Command(command)
                        else -> {
                            handleG3Character(command)
                            cuesNeedUpdate = true
                        }
                    }
                }
            }
        }

        if (cuesNeedUpdate) setCues(displayCues())
    }

    private fun handleC0Command(command: Int) {
        when (command) {
            COMMAND_NUL -> Unit
            COMMAND_ETX -> setCues(displayCues())
            COMMAND_BS -> currentCueInfoBuilder.backspace()
            COMMAND_FF -> resetCueBuilders()
            COMMAND_CR -> currentCueInfoBuilder.append('\n')
            // Clear line is not supported (nor is it by Media3).
            COMMAND_HCR -> Unit
            in COMMAND_EXT1_START..COMMAND_EXT1_END -> packetReader.skipBits(8)
            in COMMAND_P16_START..COMMAND_P16_END -> packetReader.skipBits(16)
        }
    }

    private fun handleC1Command(command: Int) {
        val reader = packetReader
        when (command) {
            in COMMAND_CW0..COMMAND_CW7 -> selectWindow(command - COMMAND_CW0)
            COMMAND_CLW -> forEachWindowInBitmap { it.clear() }
            COMMAND_DSW -> forEachWindowInBitmap { it.visible = true }
            COMMAND_HDW -> forEachWindowInBitmap { it.visible = false }
            COMMAND_TGW -> forEachWindowInBitmap { it.visible = !it.visible }
            COMMAND_DLW -> forEachWindowInBitmap { it.reset() }
            // Delay and delay cancel are not supported (nor are they by Media3).
            COMMAND_DLY -> reader.skipBits(8)
            COMMAND_DLC -> Unit
            COMMAND_RST -> resetCueBuilders()
            // The pen and window commands are ignored when the current window is not defined.
            COMMAND_SPA -> if (currentCueInfoBuilder.defined) handleSetPenAttributes() else reader.skipBits(16)
            COMMAND_SPC -> if (currentCueInfoBuilder.defined) handleSetPenColor() else reader.skipBits(24)
            COMMAND_SPL -> if (currentCueInfoBuilder.defined) handleSetPenLocation() else reader.skipBits(16)
            COMMAND_SWA -> if (currentCueInfoBuilder.defined) handleSetWindowAttributes() else reader.skipBits(32)
            in COMMAND_DF0..COMMAND_DF7 -> {
                val window = command - COMMAND_DF0
                handleDefineWindow(window)
                // A defined window becomes the current one.
                selectWindow(window)
            }
        }
    }

    private fun selectWindow(window: Int) {
        currentCueInfoBuilder = windows[window]
    }

    /** Reads the window bitmap of a C1 command: its first bit is window 7, its last window 0. */
    private inline fun forEachWindowInBitmap(action: (CueInfoBuilder) -> Unit) {
        for (i in 1..NUM_WINDOWS) {
            if (packetReader.readBit()) action(windows[NUM_WINDOWS - i])
        }
    }

    private fun handleC2Command(command: Int) {
        // CEA-708-B defines no C2 command; their parameters are skipped.
        when {
            command <= 0x07 -> Unit
            command <= 0x0F -> packetReader.skipBits(8)
            command <= 0x17 -> packetReader.skipBits(16)
            else -> packetReader.skipBits(24)
        }
    }

    private fun handleC3Command(command: Int) {
        // CEA-708-B defines no C3 command; their parameters are skipped.
        when {
            command <= 0x87 -> packetReader.skipBits(32)
            command <= 0x8F -> packetReader.skipBits(40)
            else -> {
                // 0x90-0x9F are variable length: a 2-bit type and a 6-bit length in bytes.
                packetReader.skipBits(2)
                val length = packetReader.readBits(6)
                packetReader.skipBits(8 * length)
            }
        }
    }

    private fun handleG0Character(characterCode: Int) {
        currentCueInfoBuilder.append(if (characterCode == CHARACTER_MN) '♫' else characterCode.toChar())
    }

    private fun handleG2Character(characterCode: Int) {
        // An unexpected G2 value is ignored: the specification says nothing about it.
        val character = G2_CHARACTERS[characterCode] ?: return
        currentCueInfoBuilder.append(character)
    }

    private fun handleG3Character(characterCode: Int) {
        // Any unsupported G3 character is shown as an underscore, as the specification asks.
        currentCueInfoBuilder.append(if (characterCode == 0xA0) '㏄' else '_')
    }

    private fun handleSetPenAttributes() {
        val reader = packetReader
        // First byte: text tag (4), offset (2) and pen size (2), none of them supported.
        reader.skipBits(8)
        // Second byte.
        val italicsToggle = reader.readBit()
        val underlineToggle = reader.readBit()
        // Edge type (3) and font style (3), not supported.
        reader.skipBits(6)
        currentCueInfoBuilder.setPenAttributes(italicsToggle, underlineToggle)
    }

    private fun handleSetPenColor() {
        val reader = packetReader
        // First byte: foreground opacity and RGB.
        val foregroundO = reader.readBits(2)
        val foregroundColor = readCeaColor(foregroundO)
        // Second byte: background opacity and RGB.
        val backgroundO = reader.readBits(2)
        val backgroundColor = readCeaColor(backgroundO)
        // Third byte: null padding and the edge colour, not supported.
        reader.skipBits(8)
        currentCueInfoBuilder.setPenColor(foregroundColor, backgroundColor)
    }

    private fun readCeaColor(opacity: Int): Int {
        val red = packetReader.readBits(2)
        val green = packetReader.readBits(2)
        val blue = packetReader.readBits(2)
        return argbFromCeaColor(red, green, blue, opacity)
    }

    private fun handleSetPenLocation() {
        val reader = packetReader
        // First byte: null padding and the row.
        reader.skipBits(4)
        val row = reader.readBits(4)
        // Second byte: null padding and the column, not supported.
        reader.skipBits(8)
        currentCueInfoBuilder.setPenLocation(row)
    }

    private fun handleSetWindowAttributes() {
        val reader = packetReader
        // First byte: fill opacity and RGB.
        val fillO = reader.readBits(2)
        val fillColor = readCeaColor(fillO)
        // Second byte: border type (low 2 bits) and border colour; third byte: border type (top
        // bit), word wrap, print direction and scroll direction. Only the fill colour and the
        // justification are supported.
        reader.skipBits(8 + 6)
        val justification = reader.readBits(2)
        // Fourth byte: effect speed, effect direction and display effect, not supported.
        reader.skipBits(8)
        currentCueInfoBuilder.setWindowAttributes(fillColor, justification)
    }

    private fun handleDefineWindow(window: Int) {
        val reader = packetReader
        // First byte: null padding, visible, row and column locks (ANSI/CTA-708-E S-2023 8.4.7
        // says to ignore them and assume true), priority.
        reader.skipBits(2)
        val visible = reader.readBit()
        reader.skipBits(2)
        val priority = reader.readBits(3)
        // Second byte.
        val relativePositioning = reader.readBit()
        val verticalAnchor = reader.readBits(7)
        // Third byte.
        val horizontalAnchor = reader.readBits(8)
        // Fourth byte.
        val anchorId = reader.readBits(4)
        val rowCount = reader.readBits(4)
        // Fifth byte: null padding and the column count, not supported.
        reader.skipBits(8)
        // Sixth byte.
        reader.skipBits(2)
        val windowStyle = reader.readBits(3)
        val penStyle = reader.readBits(3)

        windows[window].defineWindow(
            visible = visible,
            priority = priority,
            relativePositioning = relativePositioning,
            verticalAnchor = verticalAnchor,
            horizontalAnchor = horizontalAnchor,
            rowCount = rowCount,
            anchorId = anchorId,
            windowStyleId = windowStyle,
            penStyleId = penStyle,
        )
    }

    private fun displayCues(): List<Cea708Cue> =
        windows
            .filter { !it.isEmpty() && it.visible }
            .mapNotNull { it.build() }
            // Least important first (highest priority value), so the most important draws on top.
            .sortedByDescending { it.second }
            .map { it.first }

    private fun setCues(newCues: List<Cea708Cue>) {
        if (newCues == cues) return
        cues = newCues
        cuesUpdateMs = currentTimeMs
    }

    private fun resetCueBuilders() {
        windows.forEach { it.reset() }
    }

    /** A DTVCC packet being received: its header byte is not stored. */
    private class DtvCcPacket(
        packetSize: Int,
    ) {
        val data = ByteArray(2 * packetSize - 1)
        var currentIndex = 0
            private set

        val isComplete: Boolean get() = currentIndex == data.size

        fun add(byte: Int) {
            if (currentIndex < data.size) data[currentIndex++] = byte.toByte()
        }
    }

    /** A big-endian bit reader over the first bytes of an array; reads past the end give 0. */
    private class BitReader {
        private var data = ByteArray(0)
        private var byteLimit = 0

        /** The position in bits. */
        var position = 0
            private set

        fun reset(
            data: ByteArray,
            byteLimit: Int,
        ) {
            this.data = data
            this.byteLimit = byteLimit
            position = 0
        }

        fun bitsLeft(): Int = byteLimit * 8 - position

        fun readBit(): Boolean = readBits(1) == 1

        fun readBits(count: Int): Int {
            var value = 0
            repeat(count) {
                val byteIndex = position shr 3
                val bit =
                    if (byteIndex < byteLimit) (data[byteIndex].toInt() shr (7 - (position and 7))) and 1 else 0
                value = (value shl 1) or bit
                position++
            }
            return value
        }

        fun skipBits(count: Int) {
            position += count
        }

        fun skipBytes(count: Int) {
            position += count * 8
        }
    }

    /** The state of one caption window. */
    private class CueInfoBuilder {
        private val rolledUpCaptions = mutableListOf<StyledLine>()
        private val captionStringBuilder = StringBuilder()

        // Spans already closed on the current line.
        private val closedSpans = mutableListOf<SubtitleSpan>()

        // Window properties.
        var defined = false
            private set
        var visible = false
        private var priority = DEFAULT_PRIORITY
        private var relativePositioning = false
        private var verticalAnchor = 0
        private var horizontalAnchor = 0
        private var anchorId = 0
        private var rowCount = MAXIMUM_ROW_COUNT
        private var justification = JUSTIFICATION_LEFT
        private var windowStyleId = 0
        private var penStyleId = 0
        private var windowFillColor = COLOR_SOLID_BLACK

        // Pen properties.
        private var italicsStartPosition = UNSET
        private var underlineStartPosition = UNSET
        private var foregroundColorStartPosition = UNSET
        private var foregroundColor = COLOR_SOLID_WHITE
        private var backgroundColorStartPosition = UNSET
        private var backgroundColor = COLOR_SOLID_BLACK
        private var row = 0

        init {
            reset()
        }

        fun isEmpty(): Boolean = !defined || (rolledUpCaptions.isEmpty() && captionStringBuilder.isEmpty())

        fun reset() {
            clear()
            defined = false
            visible = false
            priority = DEFAULT_PRIORITY
            relativePositioning = false
            verticalAnchor = 0
            horizontalAnchor = 0
            anchorId = 0
            rowCount = MAXIMUM_ROW_COUNT
            justification = JUSTIFICATION_LEFT
            windowStyleId = 0
            penStyleId = 0
            windowFillColor = COLOR_SOLID_BLACK
            foregroundColor = COLOR_SOLID_WHITE
            backgroundColor = COLOR_SOLID_BLACK
        }

        fun clear() {
            rolledUpCaptions.clear()
            captionStringBuilder.clear()
            closedSpans.clear()
            italicsStartPosition = UNSET
            underlineStartPosition = UNSET
            foregroundColorStartPosition = UNSET
            backgroundColorStartPosition = UNSET
            row = 0
        }

        fun defineWindow(
            visible: Boolean,
            priority: Int,
            relativePositioning: Boolean,
            verticalAnchor: Int,
            horizontalAnchor: Int,
            rowCount: Int,
            anchorId: Int,
            windowStyleId: Int,
            penStyleId: Int,
        ) {
            defined = true
            this.visible = visible
            this.priority = priority
            this.relativePositioning = relativePositioning
            this.verticalAnchor = verticalAnchor
            this.horizontalAnchor = horizontalAnchor
            this.anchorId = anchorId

            // The row count is sent minus one.
            if (this.rowCount != rowCount + 1) {
                this.rowCount = rowCount + 1
                // Drop the rolled-up rows that no longer fit.
                trimRolledUpCaptions()
            }

            if (windowStyleId != 0 && this.windowStyleId != windowStyleId) {
                this.windowStyleId = windowStyleId
                // Window styles are 1-based; only their fill and justification are supported.
                setWindowAttributes(
                    WINDOW_STYLE_FILL[windowStyleId - 1],
                    WINDOW_STYLE_JUSTIFICATION[windowStyleId - 1],
                )
            }

            if (penStyleId != 0 && this.penStyleId != penStyleId) {
                this.penStyleId = penStyleId
                // Pen styles are 1-based; they differ only by their background (and the edge type
                // and font, not supported).
                setPenAttributes(italicsToggle = false, underlineToggle = false)
                setPenColor(COLOR_SOLID_WHITE, PEN_STYLE_BACKGROUND[penStyleId - 1])
            }
        }

        fun setWindowAttributes(
            fillColor: Int,
            justification: Int,
        ) {
            windowFillColor = fillColor
            this.justification = justification
        }

        fun setPenAttributes(
            italicsToggle: Boolean,
            underlineToggle: Boolean,
        ) {
            val length = captionStringBuilder.length
            if (italicsStartPosition != UNSET) {
                if (!italicsToggle) {
                    closeSpan(SubtitleSpan(italicsStartPosition, length, italic = true))
                    italicsStartPosition = UNSET
                }
            } else if (italicsToggle) {
                italicsStartPosition = length
            }

            if (underlineStartPosition != UNSET) {
                if (!underlineToggle) {
                    closeSpan(SubtitleSpan(underlineStartPosition, length, underline = true))
                    underlineStartPosition = UNSET
                }
            } else if (underlineToggle) {
                underlineStartPosition = length
            }
        }

        fun setPenColor(
            foregroundColor: Int,
            backgroundColor: Int,
        ) {
            val length = captionStringBuilder.length
            // Unlike Media3, a colour span is closed whenever the colour changes (back to the
            // default included), and a repeated colour keeps its span open.
            if (this.foregroundColor != foregroundColor) {
                if (foregroundColorStartPosition != UNSET) {
                    closeSpan(SubtitleSpan(foregroundColorStartPosition, length, color = this.foregroundColor))
                }
                this.foregroundColor = foregroundColor
                foregroundColorStartPosition = UNSET
            }
            if (foregroundColor != COLOR_SOLID_WHITE && foregroundColorStartPosition == UNSET) {
                foregroundColorStartPosition = length
            }

            if (this.backgroundColor != backgroundColor) {
                if (backgroundColorStartPosition != UNSET) {
                    closeSpan(
                        SubtitleSpan(backgroundColorStartPosition, length, backgroundColor = this.backgroundColor),
                    )
                }
                this.backgroundColor = backgroundColor
                backgroundColorStartPosition = UNSET
            }
            if (backgroundColor != COLOR_SOLID_BLACK && backgroundColorStartPosition == UNSET) {
                backgroundColorStartPosition = length
            }
        }

        fun setPenLocation(row: Int) {
            // Pen locations are not supported inside a window: a new row starts a new line, so
            // that words of different rows are not run together.
            if (this.row != row) append('\n')
            this.row = row
        }

        fun backspace() {
            val length = captionStringBuilder.length
            if (length == 0) return
            val newLength = length - 1
            captionStringBuilder.deleteAt(newLength)
            // Spans shrink with the text; empty ones go.
            val shrunk =
                closedSpans.mapNotNull { span ->
                    val end = minOf(span.end, newLength)
                    if (end > span.start) span.copy(end = end) else null
                }
            closedSpans.clear()
            closedSpans += shrunk
            italicsStartPosition = clampStart(italicsStartPosition, newLength)
            underlineStartPosition = clampStart(underlineStartPosition, newLength)
            foregroundColorStartPosition = clampStart(foregroundColorStartPosition, newLength)
            backgroundColorStartPosition = clampStart(backgroundColorStartPosition, newLength)
        }

        fun append(char: Char) {
            if (char != '\n') {
                captionStringBuilder.append(char)
                return
            }
            rolledUpCaptions += buildCurrentLine()
            captionStringBuilder.clear()
            closedSpans.clear()
            // The open styles carry on from the start of the new line.
            if (italicsStartPosition != UNSET) italicsStartPosition = 0
            if (underlineStartPosition != UNSET) underlineStartPosition = 0
            if (foregroundColorStartPosition != UNSET) foregroundColorStartPosition = 0
            if (backgroundColorStartPosition != UNSET) backgroundColorStartPosition = 0
            trimRolledUpCaptions()
            row = rolledUpCaptions.size
        }

        /** The window as a cue, paired with its priority, or null when it holds nothing. */
        fun build(): Pair<Cea708Cue, Int>? {
            if (isEmpty()) return null

            // Rolled-up rows first, one per line, then the current row.
            val text = StringBuilder()
            val spans = mutableListOf<SubtitleSpan>()
            for (line in rolledUpCaptions) {
                line.appendTo(text, spans)
                text.append('\n')
            }
            buildCurrentLine().appendTo(text, spans)

            // Right-to-left text is not supported: left is always the start.
            val textAlignment =
                when (justification) {
                    JUSTIFICATION_RIGHT -> SubtitleLayout.TextAlignment.END
                    JUSTIFICATION_CENTER -> SubtitleLayout.TextAlignment.CENTER
                    // Full justification is shown as left justification.
                    else -> SubtitleLayout.TextAlignment.START
                }

            val horizontalSize = if (relativePositioning) RELATIVE_CUE_SIZE else HORIZONTAL_SIZE
            val verticalSize = if (relativePositioning) RELATIVE_CUE_SIZE else VERTICAL_SIZE
            // Screen-edge padding: the anchor grid covers the middle 90 %.
            val position = horizontalAnchor.toFloat() / horizontalSize * 0.9f + 0.05f
            val line = verticalAnchor.toFloat() / verticalSize * 0.9f + 0.05f

            // The anchor point of the window:
            //   0-----1-----2
            //   |           |
            //   3     4     5
            //   |           |
            //   6-----7-----8
            val lineAnchor = ANCHORS[(anchorId / 3).coerceAtMost(2)]
            val positionAnchor = ANCHORS[anchorId % 3]

            val cue =
                Cea708Cue(
                    text = text.toString(),
                    spans = spans,
                    layout =
                        SubtitleLayout(
                            line = line,
                            lineType = SubtitleLayout.LineType.FRACTION,
                            lineAnchor = lineAnchor,
                            position = position,
                            positionAnchor = positionAnchor,
                            textAlignment = textAlignment,
                            // A solid black fill is the default window colour: left to the player.
                            windowColor = windowFillColor.takeIf { it != COLOR_SOLID_BLACK },
                        ),
                )
            return cue to priority
        }

        private fun trimRolledUpCaptions() {
            while (rolledUpCaptions.isNotEmpty() &&
                (rolledUpCaptions.size >= rowCount || rolledUpCaptions.size >= MAXIMUM_ROW_COUNT)
            ) {
                rolledUpCaptions.removeAt(0)
            }
        }

        private fun closeSpan(span: SubtitleSpan) {
            if (span.end > span.start) closedSpans += span
        }

        private fun buildCurrentLine(): StyledLine {
            val length = captionStringBuilder.length
            val spans = closedSpans.toMutableList()
            if (length > 0) {
                // The styles still open run to the end of the line.
                if (italicsStartPosition != UNSET && italicsStartPosition < length) {
                    spans += SubtitleSpan(italicsStartPosition, length, italic = true)
                }
                if (underlineStartPosition != UNSET && underlineStartPosition < length) {
                    spans += SubtitleSpan(underlineStartPosition, length, underline = true)
                }
                if (foregroundColorStartPosition != UNSET && foregroundColorStartPosition < length) {
                    spans += SubtitleSpan(foregroundColorStartPosition, length, color = foregroundColor)
                }
                if (backgroundColorStartPosition != UNSET && backgroundColorStartPosition < length) {
                    spans += SubtitleSpan(backgroundColorStartPosition, length, backgroundColor = backgroundColor)
                }
            }
            return StyledLine(captionStringBuilder.toString(), spans)
        }

        private fun clampStart(
            start: Int,
            length: Int,
        ): Int = if (start == UNSET) UNSET else minOf(start, length)
    }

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
        const val UNSET = -1
        const val NUM_WINDOWS = 8

        const val DTVCC_PACKET_DATA = 0x02
        const val DTVCC_PACKET_START = 0x03
        const val CC_VALID_FLAG = 0x04

        // Base command groups.
        const val GROUP_C0_END = 0x1F // Miscellaneous control codes
        const val GROUP_G0_END = 0x7F // ASCII printable characters
        const val GROUP_C1_END = 0x9F // Captioning command control codes

        // Extended command groups.
        const val GROUP_C2_END = 0x1F // Extended control code set 1
        const val GROUP_G2_END = 0x7F // Extended miscellaneous characters
        const val GROUP_C3_END = 0x9F // Extended control code set 2

        // C0 commands.
        const val COMMAND_NUL = 0x00
        const val COMMAND_ETX = 0x03 // End of text
        const val COMMAND_BS = 0x08 // Backspace
        const val COMMAND_FF = 0x0C // Form feed (flush)
        const val COMMAND_CR = 0x0D // Carriage return
        const val COMMAND_HCR = 0x0E // Clear line
        const val COMMAND_EXT1 = 0x10 // Extended control code flag
        const val COMMAND_EXT1_START = 0x11
        const val COMMAND_EXT1_END = 0x17
        const val COMMAND_P16_START = 0x18
        const val COMMAND_P16_END = 0x1F

        // C1 commands.
        const val COMMAND_CW0 = 0x80 // Set current window 0
        const val COMMAND_CW7 = 0x87 // Set current window 7
        const val COMMAND_CLW = 0x88 // Clear windows (+1 byte)
        const val COMMAND_DSW = 0x89 // Display windows (+1 byte)
        const val COMMAND_HDW = 0x8A // Hide windows (+1 byte)
        const val COMMAND_TGW = 0x8B // Toggle windows (+1 byte)
        const val COMMAND_DLW = 0x8C // Delete windows (+1 byte)
        const val COMMAND_DLY = 0x8D // Delay (+1 byte)
        const val COMMAND_DLC = 0x8E // Delay cancel
        const val COMMAND_RST = 0x8F // Reset
        const val COMMAND_SPA = 0x90 // Set pen attributes (+2 bytes)
        const val COMMAND_SPC = 0x91 // Set pen color (+3 bytes)
        const val COMMAND_SPL = 0x92 // Set pen location (+2 bytes)
        const val COMMAND_SWA = 0x97 // Set window attributes (+4 bytes)
        const val COMMAND_DF0 = 0x98 // Define window 0 (+6 bytes)
        const val COMMAND_DF7 = 0x9F // Define window 7 (+6 bytes)

        // G0 music note.
        const val CHARACTER_MN = 0x7F

        // G2 characters.
        val G2_CHARACTERS: Map<Int, Char> =
            mapOf(
                0x20 to ' ', // Transparent space
                0x21 to ' ', // Non-breaking transparent space
                0x25 to '…',
                0x2A to 'Š',
                0x2C to 'Œ',
                0x30 to '█',
                0x31 to '‘',
                0x32 to '’',
                0x33 to '“',
                0x34 to '”',
                0x35 to '•',
                0x39 to '™',
                0x3A to 'š',
                0x3C to 'œ',
                0x3D to '℠',
                0x3F to 'Ÿ',
                0x76 to '⅛',
                0x77 to '⅜',
                0x78 to '⅝',
                0x79 to '⅞',
                0x7A to '│',
                0x7B to '┐',
                0x7C to '└',
                0x7D to '─',
                0x7E to '┘',
                0x7F to '┌',
            )

        // Window geometry: the anchor grid of relative and absolute positioning.
        const val RELATIVE_CUE_SIZE = 99
        const val VERTICAL_SIZE = 74
        const val HORIZONTAL_SIZE = 209

        const val DEFAULT_PRIORITY = 4
        const val MAXIMUM_ROW_COUNT = 15

        const val JUSTIFICATION_LEFT = 0
        const val JUSTIFICATION_RIGHT = 1
        const val JUSTIFICATION_CENTER = 2

        val ANCHORS =
            arrayOf(SubtitleLayout.Anchor.START, SubtitleLayout.Anchor.MIDDLE, SubtitleLayout.Anchor.END)

        val COLOR_SOLID_WHITE = argbFromCeaColor(2, 2, 2, 0)
        val COLOR_SOLID_BLACK = argbFromCeaColor(0, 0, 0, 0)
        val COLOR_TRANSPARENT = argbFromCeaColor(0, 0, 0, 3)

        // The predefined window styles 1 to 7 (CEA-708-B 8.4.11).
        val WINDOW_STYLE_JUSTIFICATION =
            intArrayOf(
                JUSTIFICATION_LEFT,
                JUSTIFICATION_LEFT,
                JUSTIFICATION_LEFT,
                JUSTIFICATION_LEFT,
                JUSTIFICATION_LEFT,
                JUSTIFICATION_CENTER,
                JUSTIFICATION_LEFT,
            )
        val WINDOW_STYLE_FILL =
            intArrayOf(
                COLOR_SOLID_BLACK,
                COLOR_TRANSPARENT,
                COLOR_SOLID_BLACK,
                COLOR_SOLID_BLACK,
                COLOR_TRANSPARENT,
                COLOR_SOLID_BLACK,
                COLOR_SOLID_BLACK,
            )

        // The predefined pen styles 1 to 7 (CEA-708-B 8.4.12).
        val PEN_STYLE_BACKGROUND =
            intArrayOf(
                COLOR_SOLID_BLACK,
                COLOR_SOLID_BLACK,
                COLOR_SOLID_BLACK,
                COLOR_SOLID_BLACK,
                COLOR_SOLID_BLACK,
                COLOR_TRANSPARENT,
                COLOR_TRANSPARENT,
            )

        /**
         * An ARGB colour from 2-bit CEA-708 components, in the minimum colour list (each component
         * off or full). Opacity 0 is solid, 1 flashing (shown solid), 2 translucent, 3 transparent.
         */
        fun argbFromCeaColor(
            red: Int,
            green: Int,
            blue: Int,
            opacity: Int,
        ): Int {
            val alpha =
                when (opacity) {
                    2 -> 127
                    3 -> 0
                    else -> 255
                }
            return (alpha shl 24) or
                ((if (red > 1) 255 else 0) shl 16) or
                ((if (green > 1) 255 else 0) shl 8) or
                (if (blue > 1) 255 else 0)
        }
    }
}
