package dev.nucleusframework.mediaplayer.engine.demuxed

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClosedCaptionsTest {
    @Test
    fun extractsCcDataFromH264SeiWithEmulationPrevention() {
        // cc_data whose bytes form 00 00 0x: escaped in the NAL unit, restored by the reader.
        val triplets = intArrayOf(0xFC, 0x00, 0x00, 0xFC, 0x01, 0x02)
        val sample = annexB(slice(), h264Sei(triplets))

        val cc = ClosedCaptions.extractCcData(sample, hevc = false)!!

        assertEquals(triplets.toList(), cc.map { it.toInt() and 0xFF })
    }

    @Test
    fun ignoresOtherSeiAndOtherProviders() {
        val otherProvider = intArrayOf(0xB5, 0x00, 0x2F) + ga94Payload(intArrayOf(0xFC, 0x94, 0x20)).drop(3)
        val sample = annexB(sei(nalHeader = intArrayOf(0x06), type = 4, payload = otherProvider))
        assertNull(ClosedCaptions.extractCcData(sample, hevc = false))
        assertNull(ClosedCaptions.extractCcData(annexB(slice()), hevc = false))
    }

    @Test
    fun readsHevcPrefixSei() {
        val triplets = intArrayOf(0xFC, 0x94, 0x20)
        val sample = annexB(sei(nalHeader = intArrayOf(39 shl 1, 0x01), type = 4, payload = ga94Payload(triplets)))
        assertEquals(triplets.toList(), ClosedCaptions.extractCcData(sample, hevc = true)!!.map { it.toInt() and 0xFF })
    }

    @Test
    fun decodesPopOnCea608InPresentationOrder() {
        val captions = ClosedCaptions()
        // Decode order differs from presentation order: the end of caption comes first in the stream.
        captions.onVideoSample(annexB(h264Sei(cc608(0x14, 0x2F))), timeUs = 66_000, hevc = false) // EOC
        captions.onVideoSample(annexB(h264Sei(cc608(0x14, 0x20))), timeUs = 0, hevc = false) // RCL
        captions.onVideoSample(annexB(h264Sei(cc608('H'.code, 'I'.code))), timeUs = 33_000, hevc = false)

        assertTrue(ClosedCaptions.Channel.CEA608 in captions.channels)
        captions.advance(40_000)
        assertTrue(captions.cues(ClosedCaptions.Channel.CEA608).isEmpty())
        captions.advance(70_000)
        assertEquals(listOf("HI"), captions.cues(ClosedCaptions.Channel.CEA608).map { it.text.trim() })

        captions.flush()
        assertTrue(captions.cues(ClosedCaptions.Channel.CEA608).isEmpty())
    }

    private fun cc608(
        b1: Int,
        b2: Int,
    ) = intArrayOf(0xFC, oddParity(b1), oddParity(b2))

    private fun oddParity(b: Int): Int = if (b.countOneBits() % 2 == 0) b or 0x80 else b

    private fun h264Sei(triplets: IntArray) =
        sei(nalHeader = intArrayOf(0x06), type = 4, payload = ga94Payload(triplets))

    private fun ga94Payload(triplets: IntArray): IntArray =
        intArrayOf(0xB5, 0x00, 0x31, 'G'.code, 'A'.code, '9'.code, '4'.code, 0x03, 0x40 or (triplets.size / 3), 0xFF) +
            triplets + intArrayOf(0xFF)

    /** A SEI NAL unit holding one message, escaped as in a stream. */
    private fun sei(
        nalHeader: IntArray,
        type: Int,
        payload: IntArray,
    ): IntArray = nalHeader + escape(intArrayOf(type, payload.size) + payload + intArrayOf(0x80))

    private fun slice() = intArrayOf(0x65, 0x88, 0x84, 0x00)

    private fun escape(rbsp: IntArray): IntArray {
        val out = ArrayList<Int>()
        var zeros = 0
        for (b in rbsp) {
            if (zeros >= 2 && b <= 3) {
                out += 3
                zeros = 0
            }
            out += b
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.toIntArray()
    }

    private fun annexB(vararg nals: IntArray): ByteArray =
        nals.flatMap { listOf(0, 0, 0, 1) + it.toList() }.map { it.toByte() }.toByteArray()
}
