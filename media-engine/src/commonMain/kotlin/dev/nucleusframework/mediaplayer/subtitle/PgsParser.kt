/*
 * Derived from AndroidX Media3 1.10.1 `androidx.media3.extractor.text.pgs.PgsParser`
 * (Copyright (C) 2016 The Android Open Source Project, Apache License 2.0).
 */

// A port of Media3's format state machine: kept close to the original.
@file:Suppress("MagicNumber", "ComplexCondition", "LoopWithTooManyJumpStatements")

package dev.nucleusframework.mediaplayer.subtitle

/**
 * Parser for PGS (Blu-ray Presentation Graphic Stream) subtitles stored as a `.sup` file.
 *
 * A `.sup` file is a sequence of segments, each behind a 13-byte header: `"PG"`, a 90 kHz PTS
 * (4 bytes), a DTS (4 bytes), the segment type (1 byte) and the payload size (2 bytes). The
 * segments are grouped into display sets, from a presentation composition segment (PCS) to an
 * END segment; each display set is decoded the way Media3 decodes one PGS sample, into at most
 * one bitmap cue. A cue starts at the PTS of its display set and ends at the PTS of the next one
 * (a display set with no object, such as an epoch clear, only ends the previous cue), or
 * [LAST_CUE_DURATION_MS] after its start when nothing follows.
 */
internal object PgsParser {
    private const val SEGMENT_TYPE_PALETTE = 0x14
    private const val SEGMENT_TYPE_OBJECT = 0x15
    private const val SEGMENT_TYPE_COMPOSITION = 0x16
    private const val SEGMENT_TYPE_END = 0x80

    private const val SEGMENT_HEADER_SIZE = 13
    private const val SAMPLE_SEGMENT_HEADER_SIZE = 3
    private const val PTS_TICKS_PER_MS = 90L

    /** How long the last cue of a file stays up when no display set ends it. */
    private const val LAST_CUE_DURATION_MS = 5_000L

    /** Parses the bytes of a `.sup` file into bitmap cues. */
    fun parse(bytes: ByteArray): SubtitleCueList {
        val displaySets = readDisplaySets(bytes)
        val cues = mutableListOf<SubtitleCue>()
        for ((index, displaySet) in displaySets.withIndex()) {
            val cue = displaySet.cue ?: continue
            val start = displaySet.timeMs
            val end = displaySets.getOrNull(index + 1)?.timeMs ?: (start + LAST_CUE_DURATION_MS)
            if (end <= start) continue
            cues += SubtitleCue(startTime = start, endTime = end, text = "", layout = cue.layout, bitmap = cue.bitmap)
        }
        return SubtitleCueList(cues)
    }

    /**
     * Decodes one display set stored as a container sample (Matroska `S_HDMV/PGS`): its segments
     * with no `.sup` header, each a type byte, a 2-byte size and the payload. Returns the cue it
     * shows (times 0), or null when it shows nothing (it then only ends the previous one).
     */
    fun parseSample(bytes: ByteArray): SubtitleCue? {
        val reader = ByteReader(bytes)
        val builder = CueBuilder()
        while (reader.bytesLeft >= SAMPLE_SEGMENT_HEADER_SIZE) {
            val type = reader.readUnsignedByte()
            val size = reader.readUnsignedShort()
            val payloadEnd = reader.position + size
            if (payloadEnd > reader.limit) break
            val segment = ByteReader(bytes, start = reader.position, limit = payloadEnd)
            when (type) {
                SEGMENT_TYPE_COMPOSITION -> builder.parseCompositionSegment(segment, size)
                SEGMENT_TYPE_PALETTE -> builder.parsePaletteSegment(segment, size)
                SEGMENT_TYPE_OBJECT -> builder.parseObjectSegment(segment, size)
                SEGMENT_TYPE_END -> break
                else -> Unit
            }
            reader.position = payloadEnd
        }
        val cue = builder.build() ?: return null
        return SubtitleCue(startTime = 0, endTime = 0, text = "", layout = cue.layout, bitmap = cue.bitmap)
    }

    private class DisplaySet(
        val timeMs: Long,
        val cue: BitmapCue?,
    )

    private class BitmapCue(
        val bitmap: SubtitleBitmap,
        val layout: SubtitleLayout,
    )

    /** Splits the file into display sets, each decoded into its cue (or none). */
    private fun readDisplaySets(bytes: ByteArray): List<DisplaySet> {
        val reader = ByteReader(bytes)
        val builder = CueBuilder()
        val displaySets = mutableListOf<DisplaySet>()
        var displaySetTimeMs: Long? = null
        while (reader.bytesLeft >= SEGMENT_HEADER_SIZE) {
            if (reader.readUnsignedByte() != 'P'.code || reader.readUnsignedByte() != 'G'.code) {
                // Not a PGS segment: the rest of the file cannot be framed.
                break
            }
            val ptsMs = reader.readUnsignedInt() / PTS_TICKS_PER_MS
            reader.skip(4) // DTS
            val type = reader.readUnsignedByte()
            val size = reader.readUnsignedShort()
            val payloadEnd = reader.position + size
            if (payloadEnd > reader.limit) break

            val segment = ByteReader(bytes, start = reader.position, limit = payloadEnd)
            when (type) {
                SEGMENT_TYPE_COMPOSITION -> {
                    // A composition opens a new display set; one left without END is dropped.
                    builder.reset()
                    displaySetTimeMs = ptsMs
                    builder.parseCompositionSegment(segment, size)
                }
                SEGMENT_TYPE_PALETTE -> builder.parsePaletteSegment(segment, size)
                SEGMENT_TYPE_OBJECT -> builder.parseObjectSegment(segment, size)
                SEGMENT_TYPE_END -> {
                    val time = displaySetTimeMs
                    if (time != null) displaySets += DisplaySet(time, builder.build())
                    builder.reset()
                    displaySetTimeMs = null
                }
                // Window definitions (0x17) and anything else are not needed to place the cue.
                else -> Unit
            }
            reader.position = payloadEnd
        }
        return displaySets
    }

    /** Accumulates the segments of one display set, as Media3's `PgsParser.CueBuilder`. */
    private class CueBuilder {
        private val colors = IntArray(256)
        private var colorsSet = false
        private var planeWidth = 0
        private var planeHeight = 0
        private var bitmapX = 0
        private var bitmapY = 0
        private var bitmapWidth = 0
        private var bitmapHeight = 0
        private var bitmapData = ByteArray(0)
        private var bitmapDataPosition = 0

        fun parsePaletteSegment(
            reader: ByteReader,
            length: Int,
        ) {
            // Two bytes (id, version) then a whole number of (index, Y, Cr, Cb, alpha) entries.
            if (length % 5 != 2) return
            reader.skip(2)
            colors.fill(0)
            repeat(length / 5) {
                val index = reader.readUnsignedByte()
                val y = reader.readUnsignedByte()
                val cr = reader.readUnsignedByte()
                val cb = reader.readUnsignedByte()
                val a = reader.readUnsignedByte()
                val r = (y + 1.40200 * (cr - 128)).toInt()
                val g = (y - 0.34414 * (cb - 128) - 0.71414 * (cr - 128)).toInt()
                val b = (y + 1.77200 * (cb - 128)).toInt()
                colors[index] = (a shl 24) or
                    (r.coerceIn(0, 255) shl 16) or
                    (g.coerceIn(0, 255) shl 8) or
                    b.coerceIn(0, 255)
            }
            colorsSet = true
        }

        fun parseObjectSegment(
            reader: ByteReader,
            length: Int,
        ) {
            if (length < 4) return
            reader.skip(3) // Object id (2 bytes), version (1 byte).
            val isFirstInSequence = (reader.readUnsignedByte() and 0x80) != 0
            var remaining = length - 4

            if (isFirstInSequence) {
                if (remaining < 7) return
                val totalLength = reader.readUnsignedInt24()
                if (totalLength < 4) return
                bitmapWidth = reader.readUnsignedShort()
                bitmapHeight = reader.readUnsignedShort()
                bitmapData = ByteArray(totalLength - 4)
                bitmapDataPosition = 0
                remaining -= 7
            }

            // Continuation segments append to the run-length data of the first one.
            val free = bitmapData.size - bitmapDataPosition
            if (free > 0 && remaining > 0) {
                val count = minOf(remaining, free)
                reader.readBytes(bitmapData, bitmapDataPosition, count)
                bitmapDataPosition += count
            }
        }

        fun parseCompositionSegment(
            reader: ByteReader,
            length: Int,
        ) {
            // Shorter than 19 bytes: no composition object, nothing to show.
            if (length < 19) return
            planeWidth = reader.readUnsignedShort()
            planeHeight = reader.readUnsignedShort()
            // Frame rate, composition number, state, palette update flag, palette id, object
            // count, object id, window id, cropped flag.
            reader.skip(11)
            bitmapX = reader.readUnsignedShort()
            bitmapY = reader.readUnsignedShort()
        }

        fun build(): BitmapCue? {
            if (planeWidth == 0 ||
                planeHeight == 0 ||
                bitmapWidth == 0 ||
                bitmapHeight == 0 ||
                bitmapData.isEmpty() ||
                bitmapDataPosition != bitmapData.size ||
                !colorsSet
            ) {
                return null
            }
            val pixels = decodeRunLength(bitmapData, colors, IntArray(bitmapWidth * bitmapHeight))
            val layout =
                SubtitleLayout(
                    line = bitmapY.toFloat() / planeHeight,
                    lineType = SubtitleLayout.LineType.FRACTION,
                    lineAnchor = SubtitleLayout.Anchor.START,
                    position = bitmapX.toFloat() / planeWidth,
                    positionAnchor = SubtitleLayout.Anchor.START,
                    size = bitmapWidth.toFloat() / planeWidth,
                    bitmapHeight = bitmapHeight.toFloat() / planeHeight,
                )
            return BitmapCue(SubtitleBitmap(bitmapWidth, bitmapHeight, pixels), layout)
        }

        fun reset() {
            planeWidth = 0
            planeHeight = 0
            bitmapX = 0
            bitmapY = 0
            bitmapWidth = 0
            bitmapHeight = 0
            bitmapData = ByteArray(0)
            bitmapDataPosition = 0
            colorsSet = false
        }

        /**
         * Decodes the PGS run-length encoding into [pixels]: a non-zero byte is one pixel of that
         * palette entry; `0x00` introduces a run (`0x00 0x00` ends a line and is skipped, as the
         * run lengths already fill each row).
         */
        private fun decodeRunLength(
            data: ByteArray,
            colors: IntArray,
            pixels: IntArray,
        ): IntArray {
            val reader = ByteReader(data)
            var index = 0
            while (index < pixels.size && reader.bytesLeft > 0) {
                val colorIndex = reader.readUnsignedByte()
                if (colorIndex != 0) {
                    pixels[index++] = colors[colorIndex]
                    continue
                }
                if (reader.bytesLeft == 0) break
                val switchBits = reader.readUnsignedByte()
                if (switchBits == 0) continue
                val runLength =
                    if ((switchBits and 0x40) == 0) {
                        switchBits and 0x3F
                    } else {
                        if (reader.bytesLeft == 0) break
                        ((switchBits and 0x3F) shl 8) or reader.readUnsignedByte()
                    }
                val color =
                    if ((switchBits and 0x80) == 0) {
                        colors[0]
                    } else {
                        if (reader.bytesLeft == 0) break
                        colors[reader.readUnsignedByte()]
                    }
                val end = minOf(index + runLength, pixels.size)
                pixels.fill(color, index, end)
                index = end
            }
            return pixels
        }
    }

    /** Big-endian reads over `bytes[start until limit]`, the few `ParsableByteArray` reads needed. */
    private class ByteReader(
        private val bytes: ByteArray,
        start: Int = 0,
        val limit: Int = bytes.size,
    ) {
        var position: Int = start

        val bytesLeft: Int get() = limit - position

        fun readUnsignedByte(): Int = bytes[position++].toInt() and 0xFF

        fun readUnsignedShort(): Int = (readUnsignedByte() shl 8) or readUnsignedByte()

        fun readUnsignedInt24(): Int = (readUnsignedShort() shl 8) or readUnsignedByte()

        fun readUnsignedInt(): Long = (readUnsignedShort().toLong() shl 16) or readUnsignedShort().toLong()

        fun skip(count: Int) {
            position += count
        }

        fun readBytes(
            target: ByteArray,
            offset: Int,
            count: Int,
        ) {
            bytes.copyInto(target, offset, position, position + count)
            position += count
        }
    }
}
