// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.FlacMetadataReader), Apache License 2.0.
// Only readSeekTableMetadataBlock(ParsableByteArray) is kept: the ExtractorInput readers serve the
// FLAC extractor, not Ogg.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.ParsableByteArray

/** Reads FLAC metadata blocks. */
internal object FlacMetadataReader {
    private const val SEEK_POINT_SIZE = 18

    /**
     * Reads a FLAC seek table metadata block from [data], whose position is at the block (header
     * included); leaves the position after the block (placeholder points included). Returns the
     * seek table without its placeholder points.
     */
    fun readSeekTableMetadataBlock(data: ParsableByteArray): FlacStreamMetadata.SeekTable {
        data.skipBytes(1)
        val length = data.readUnsignedInt24()
        val seekTableEndPosition = data.getPosition().toLong() + length
        val seekPointCount = length / SEEK_POINT_SIZE
        var pointSampleNumbers = LongArray(seekPointCount)
        var pointOffsets = LongArray(seekPointCount)
        for (i in 0 until seekPointCount) {
            // The sample number is expected to fit in a signed long, except for a placeholder (-1).
            val sampleNumber = data.readLong()
            if (sampleNumber == -1L) {
                pointSampleNumbers = pointSampleNumbers.copyOf(i)
                pointOffsets = pointOffsets.copyOf(i)
                break
            }
            pointSampleNumbers[i] = sampleNumber
            pointOffsets[i] = data.readLong()
            data.skipBytes(2)
        }
        data.skipBytes((seekTableEndPosition - data.getPosition()).toInt())
        return FlacStreamMetadata.SeekTable(pointSampleNumbers, pointOffsets)
    }
}
