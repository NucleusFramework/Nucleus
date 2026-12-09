package dev.nucleusframework.mediaplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Cea708DecoderTest {
    private val decoder = Cea708Decoder()
    private val encoder = PacketEncoder()

    @Test
    fun definedWindowShowsItsText() {
        // Two rows (the row count is sent minus one).
        decoder.decode(encoder.packet(defineWindow(rowCount = 1) + text("HELLO")), timeMs = 1_000)

        val cue = decoder.cues.single()
        assertEquals("HELLO", cue.text)
        assertTrue(cue.spans.isEmpty())
        assertEquals(SubtitleLayout.LineType.FRACTION, cue.layout.lineType)
        assertEquals(0.05f, cue.layout.line)
        assertEquals(0.05f, cue.layout.position)
        assertEquals(SubtitleLayout.Anchor.START, cue.layout.lineAnchor)
        assertEquals(SubtitleLayout.Anchor.START, cue.layout.positionAnchor)
        assertEquals(SubtitleLayout.TextAlignment.START, cue.layout.textAlignment)
        // A solid black fill is the default: left to the player.
        assertNull(cue.layout.windowColor)
        assertEquals(1_000L, decoder.cuesUpdateMs)

        // A carriage return starts a new line in the same window.
        decoder.decode(encoder.packet(intArrayOf(CR) + text("WORLD")), timeMs = 2_000)

        assertEquals("HELLO\nWORLD", decoder.cues.single().text)
        assertEquals(2_000L, decoder.cuesUpdateMs)
    }

    @Test
    fun hiddenWindowShowsOnceDisplayed() {
        decoder.decode(encoder.packet(defineWindow(visible = false) + text("LATER")), timeMs = 0)
        assertTrue(decoder.cues.isEmpty())

        decoder.decode(encoder.packet(intArrayOf(DSW, 0x01)), timeMs = 500)

        assertEquals("LATER", decoder.cues.single().text)
        assertEquals(500L, decoder.cuesUpdateMs)

        decoder.decode(encoder.packet(intArrayOf(HDW, 0x01)), timeMs = 900)
        assertTrue(decoder.cues.isEmpty())
    }

    @Test
    fun penColorItalicAndUnderlineStyleText() {
        decoder.decode(
            encoder.packet(
                defineWindow() +
                    setPenColor(foreground = RED_CEA) + text("AB") +
                    setPenColor(foreground = WHITE_CEA) + setPenAttributes(italic = true) + text("CD") +
                    setPenAttributes(underline = true) + text("E"),
            ),
            timeMs = 0,
        )

        val cue = decoder.cues.single()
        assertEquals("ABCDE", cue.text)
        assertEquals(
            listOf(
                SubtitleSpan(0, 2, color = 0xFFFF0000.toInt()),
                SubtitleSpan(2, 4, italic = true),
                // Still open: it runs to the end of the line.
                SubtitleSpan(4, 5, underline = true),
            ),
            cue.spans,
        )
    }

    @Test
    fun openStylesCarryOnToTheNextLine() {
        decoder.decode(
            encoder.packet(defineWindow(rowCount = 1) + setPenAttributes(italic = true) + text("AB")),
            timeMs = 0,
        )
        decoder.decode(encoder.packet(intArrayOf(CR) + text("CD")), timeMs = 100)

        val cue = decoder.cues.single()
        assertEquals("AB\nCD", cue.text)
        assertEquals(listOf(SubtitleSpan(0, 2, italic = true), SubtitleSpan(3, 5, italic = true)), cue.spans)
    }

    @Test
    fun windowAttributesSetFillColorAndJustification() {
        decoder.decode(
            encoder.packet(defineWindow() + setWindowAttributes(fill = BLUE_CEA, justification = 2) + text("HI")),
            timeMs = 0,
        )

        val layout = decoder.cues.single().layout
        assertEquals(0xFF0000FF.toInt(), layout.windowColor)
        assertEquals(SubtitleLayout.TextAlignment.CENTER, layout.textAlignment)
    }

    @Test
    fun clearAndDeleteWindows() {
        decoder.decode(encoder.packet(defineWindow(window = 0, priority = 0) + text("ONE")), timeMs = 0)
        decoder.decode(encoder.packet(defineWindow(window = 1, priority = 1) + text("TWO")), timeMs = 100)
        // Least important (highest priority value) first, so the most important draws on top.
        assertEquals(listOf("TWO", "ONE"), decoder.cues.map { it.text })

        // Clearing empties window 0 but keeps it defined and visible.
        decoder.decode(encoder.packet(intArrayOf(CLW, 0x01)), timeMs = 200)
        assertEquals(listOf("TWO"), decoder.cues.map { it.text })
        decoder.decode(encoder.packet(intArrayOf(CW0) + text("NEW")), timeMs = 300)
        assertEquals(listOf("TWO", "NEW"), decoder.cues.map { it.text })

        // Deleting forgets both windows: text sent to them is no longer shown.
        decoder.decode(encoder.packet(intArrayOf(DLW, 0x03)), timeMs = 400)
        assertTrue(decoder.cues.isEmpty())
        decoder.decode(encoder.packet(intArrayOf(CW0) + text("X")), timeMs = 500)
        assertTrue(decoder.cues.isEmpty())
        assertEquals(400L, decoder.cuesUpdateMs)
    }

    @Test
    fun windowAnchorPlacesTheCue() {
        // Absolute positioning, anchored at its bottom-right corner on the bottom-right of the grid.
        decoder.decode(
            encoder.packet(
                defineWindow(relative = false, vertical = 74, horizontal = 209, anchorId = 8) + text("A"),
            ),
            timeMs = 0,
        )
        var layout = decoder.cues.single().layout
        assertEquals(74f / 74 * 0.9f + 0.05f, layout.line)
        assertEquals(209f / 209 * 0.9f + 0.05f, layout.position)
        assertEquals(SubtitleLayout.Anchor.END, layout.lineAnchor)
        assertEquals(SubtitleLayout.Anchor.END, layout.positionAnchor)

        // Relative positioning (percentages), anchored at its centre.
        decoder.decode(
            encoder.packet(defineWindow(relative = true, vertical = 50, horizontal = 50, anchorId = 4)),
            timeMs = 100,
        )
        layout = decoder.cues.single().layout
        assertEquals(50f / 99 * 0.9f + 0.05f, layout.line)
        assertEquals(50f / 99 * 0.9f + 0.05f, layout.position)
        assertEquals(SubtitleLayout.Anchor.MIDDLE, layout.lineAnchor)
        assertEquals(SubtitleLayout.Anchor.MIDDLE, layout.positionAnchor)

        // Bottom centre.
        decoder.decode(encoder.packet(defineWindow(relative = true, vertical = 90, horizontal = 50, anchorId = 7)), 200)
        layout = decoder.cues.single().layout
        assertEquals(SubtitleLayout.Anchor.END, layout.lineAnchor)
        assertEquals(SubtitleLayout.Anchor.MIDDLE, layout.positionAnchor)
    }

    @Test
    fun ignoresOtherServicesAndCea608Data() {
        val other = Cea708Decoder(serviceNumber = 2)
        val data =
            byteArrayOf(0xFC.toByte(), 0x14, 0x20) +
                encoder.blocks(
                    block(service = 2, defineWindow() + text("ES")),
                    block(service = 1, defineWindow() + text("EN")),
                )

        decoder.decode(data, timeMs = 0)
        other.decode(data, timeMs = 0)

        assertEquals("EN", decoder.cues.single().text)
        assertEquals("ES", other.cues.single().text)
    }

    @Test
    fun sequenceDiscontinuityResetsWindows() {
        decoder.decode(encoder.packet(defineWindow() + text("HI")), timeMs = 0)
        assertEquals(1, decoder.cues.size)

        // A lost packet: the windows can no longer be trusted.
        encoder.skipPacket()
        decoder.decode(encoder.packet(intArrayOf(ETX)), timeMs = 100)

        assertTrue(decoder.cues.isEmpty())
    }

    @Test
    fun cueConvertsToSubtitleCue() {
        decoder.decode(encoder.packet(defineWindow() + text("HI")), timeMs = 0)

        val cue = decoder.cues.single().toSubtitleCue(startTime = 10, endTime = 20)

        assertEquals(SubtitleCue(10, 20, "HI", emptyList(), decoder.cues.single().layout, null), cue)
    }

    /** Builds DTVCC packets as `cc_data` triplets, with consecutive sequence numbers. */
    private class PacketEncoder {
        private var sequence = 0

        /** One packet holding one service-1 block of [commands]. */
        fun packet(commands: IntArray): ByteArray = blocks(block(service = 1, commands))

        /** One packet holding [blocks], each a service block with its header. */
        fun blocks(vararg blocks: IntArray): ByteArray {
            val data = blocks.flatMap { it.asList() }
            // A packet holds 2 * size - 1 bytes after its header, padded with null blocks.
            val size = (data.size + 2) / 2
            val padded = data + List(2 * size - 1 - data.size) { 0 }
            val header = (sequence shl 6) or (size and 0x3F)
            skipPacket()

            val triplets = mutableListOf(0xFF, header, padded[0])
            for (i in 1 until padded.size step 2) triplets += listOf(0xFE, padded[i], padded[i + 1])
            return ByteArray(triplets.size) { triplets[it].toByte() }
        }

        fun skipPacket() {
            sequence = (sequence + 1) % 4
        }
    }

    private companion object {
        const val ETX = 0x03
        const val CR = 0x0D
        const val CW0 = 0x80
        const val CLW = 0x88
        const val DSW = 0x89
        const val HDW = 0x8A
        const val DLW = 0x8C

        // 2-bit-per-component colours: 0b00RRGGBB, solid.
        const val RED_CEA = 0x20
        const val WHITE_CEA = 0x2A
        const val BLUE_CEA = 0x02

        fun block(
            service: Int,
            commands: IntArray,
        ): IntArray = intArrayOf((service shl 5) or commands.size) + commands

        fun text(value: String): IntArray = value.map { it.code }.toIntArray()

        fun defineWindow(
            window: Int = 0,
            visible: Boolean = true,
            priority: Int = 0,
            relative: Boolean = true,
            vertical: Int = 0,
            horizontal: Int = 0,
            anchorId: Int = 0,
            rowCount: Int = 0,
        ): IntArray =
            intArrayOf(
                0x98 + window,
                // Null padding, visible, row and column locks, priority.
                (if (visible) 0x20 else 0) or 0x18 or priority,
                (if (relative) 0x80 else 0) or vertical,
                horizontal,
                (anchorId shl 4) or rowCount,
                // 32 columns.
                31,
                // No predefined window or pen style.
                0,
            )

        fun setPenColor(foreground: Int): IntArray = intArrayOf(0x91, foreground, 0x00, 0x00)

        fun setPenAttributes(
            italic: Boolean = false,
            underline: Boolean = false,
        ): IntArray =
            intArrayOf(
                0x90,
                // Normal offset, standard size.
                0x05,
                (if (italic) 0x80 else 0) or (if (underline) 0x40 else 0),
            )

        fun setWindowAttributes(
            fill: Int,
            justification: Int,
        ): IntArray = intArrayOf(0x97, fill, 0x00, justification, 0x00)
    }
}
