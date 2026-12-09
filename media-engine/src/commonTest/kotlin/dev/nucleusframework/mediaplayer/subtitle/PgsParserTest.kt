package dev.nucleusframework.mediaplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PgsParserTest {
    @Test
    fun decodesDisplaySetIntoBitmapCue() {
        val sup = firstDisplaySet(ptsMs = 1_000) + clearDisplaySet(ptsMs = 3_000)

        val cues = PgsParser.parse(sup).cues

        assertEquals(1, cues.size)
        val cue = cues[0]
        assertEquals(1_000L, cue.startTime)
        assertEquals(3_000L, cue.endTime)
        assertEquals("", cue.text)

        val bitmap = assertNotNull(cue.bitmap)
        assertEquals(4, bitmap.width)
        assertEquals(2, bitmap.height)
        assertContentEquals(intArrayOf(WHITE, WHITE, GREY, GREY, 0, 0, GREY, GREY), bitmap.pixels)

        val layout = cue.layout
        assertEquals(SubtitleLayout.LineType.FRACTION, layout.lineType)
        assertEquals(0.5f, layout.position)
        assertEquals(0.5f, layout.line)
        assertEquals(SubtitleLayout.Anchor.START, layout.positionAnchor)
        assertEquals(SubtitleLayout.Anchor.START, layout.lineAnchor)
        assertEquals(4f / 1920, layout.size)
        assertEquals(2f / 1080, layout.bitmapHeight)
    }

    @Test
    fun lastCueGetsDefaultDuration() {
        val cues = PgsParser.parse(firstDisplaySet(ptsMs = 2_000)).cues

        assertEquals(1, cues.size)
        assertEquals(2_000L, cues[0].startTime)
        assertEquals(7_000L, cues[0].endTime)
    }

    @Test
    fun ignoresBytesThatAreNotPgs() {
        assertTrue(PgsParser.parse(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14)).cues.isEmpty())
    }

    private fun firstDisplaySet(ptsMs: Long): ByteArray {
        val composition =
            be16(1920) + be16(1080) +
                listOf(0x10) + be16(0) + listOf(0x80, 0, 0, 1) + // frame rate, number, state, palette, count
                be16(0) + listOf(0, 0) + // object id, window id, cropped flag
                be16(960) + be16(540)
        val window = listOf(1, 0) + be16(960) + be16(540) + be16(4) + be16(2)
        val palette =
            listOf(0, 0) +
                listOf(1, 255, 128, 128, 255) + // opaque white
                listOf(2, 16, 128, 128, 0x80) // half-transparent dark grey
        // Row 0: two single white pixels, a run of 2 grey, end of line.
        // Row 1: a run of 2 of colour 0, a run of 2 grey, end of line.
        val rle = listOf(0x01, 0x01, 0x00, 0x82, 0x02, 0x00, 0x00) + listOf(0x00, 0x02, 0x00, 0x82, 0x02, 0x00, 0x00)
        // The object is split into a first segment and a continuation.
        val objectFirst = be16(0) + listOf(0, 0x80) + be24(rle.size + 4) + be16(4) + be16(2) + rle.take(5)
        val objectLast = be16(0) + listOf(0, 0x40) + rle.drop(5)
        return segment(ptsMs, 0x16, composition) +
            segment(ptsMs, 0x17, window) +
            segment(ptsMs, 0x14, palette) +
            segment(ptsMs, 0x15, objectFirst) +
            segment(ptsMs, 0x15, objectLast) +
            segment(ptsMs, 0x80, emptyList())
    }

    private fun clearDisplaySet(ptsMs: Long): ByteArray {
        // A composition with no object: 11 bytes.
        val composition = be16(1920) + be16(1080) + listOf(0x10) + be16(1) + listOf(0x00, 0, 0, 0)
        return segment(ptsMs, 0x16, composition) + segment(ptsMs, 0x80, emptyList())
    }

    private fun segment(
        ptsMs: Long,
        type: Int,
        payload: List<Int>,
    ): ByteArray {
        val pts = ptsMs * 90
        val header =
            listOf('P'.code, 'G'.code) +
                listOf((pts shr 24).toInt(), (pts shr 16).toInt(), (pts shr 8).toInt(), pts.toInt()) +
                listOf(0, 0, 0, 0) + // DTS
                listOf(type) +
                be16(payload.size)
        return (header + payload).map { it.toByte() }.toByteArray()
    }

    private fun be16(value: Int): List<Int> = listOf((value shr 8) and 0xFF, value and 0xFF)

    private fun be24(value: Int): List<Int> = listOf((value shr 16) and 0xFF) + be16(value)

    private companion object {
        const val WHITE = -1
        val GREY = 0x80101010.toInt()
    }
}
