// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.FlacFrameReader), Apache License 2.0.
// Only readFrameBlockSizeSamplesFromKey is kept: frame header validation serves the FLAC extractor,
// not Ogg.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.ParsableByteArray

/** Reads FLAC frames. */
@Suppress("MagicNumber")
internal object FlacFrameReader {
    /**
     * The number of samples of a frame from its block size lookup key [blockSizeKey]; keys 6 and 7
     * read the size from [data], at the uncommon block size field. Returns -1 for a reserved key.
     */
    fun readFrameBlockSizeSamplesFromKey(
        data: ParsableByteArray,
        blockSizeKey: Int,
    ): Int =
        when (blockSizeKey) {
            1 -> 192
            2, 3, 4, 5 -> 576 shl (blockSizeKey - 2)
            6 -> data.readUnsignedByte() + 1
            7 -> data.readUnsignedShort() + 1
            8, 9, 10, 11, 12, 13, 14, 15 -> 256 shl (blockSizeKey - 8)
            else -> -1
        }
}
