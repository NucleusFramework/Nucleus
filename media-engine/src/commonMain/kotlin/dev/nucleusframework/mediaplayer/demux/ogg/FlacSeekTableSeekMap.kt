// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.FlacSeekTableSeekMap), Apache License 2.0.
// Nothing left out.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.DemuxUtil
import dev.nucleusframework.mediaplayer.demux.SeekMap
import dev.nucleusframework.mediaplayer.demux.SeekPoint

/** A [SeekMap] over the seek table of a FLAC stream whose first frame is at [firstFrameOffset]. */
internal class FlacSeekTableSeekMap(
    private val flacStreamMetadata: FlacStreamMetadata,
    private val firstFrameOffset: Long,
) : SeekMap {
    override val isSeekable: Boolean get() = true

    override val durationUs: Long get() = flacStreamMetadata.durationUs

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        val seekTable = checkNotNull(flacStreamMetadata.seekTable)
        val pointSampleNumbers = seekTable.pointSampleNumbers
        val pointOffsets = seekTable.pointOffsets
        val targetSampleNumber = flacStreamMetadata.getSampleNumber(timeUs)
        val index =
            DemuxUtil.binarySearchFloor(
                pointSampleNumbers,
                targetSampleNumber,
                inclusive = true,
                stayInBounds = false,
            )
        val seekPointSampleNumber = if (index == -1) 0 else pointSampleNumbers[index]
        val seekPointOffsetFromFirstFrame = if (index == -1) 0 else pointOffsets[index]
        val seekPoint = getSeekPoint(seekPointSampleNumber, seekPointOffsetFromFirstFrame)
        return if (seekPoint.timeUs == timeUs || index == pointSampleNumbers.size - 1) {
            SeekMap.SeekPoints(seekPoint)
        } else {
            SeekMap.SeekPoints(seekPoint, getSeekPoint(pointSampleNumbers[index + 1], pointOffsets[index + 1]))
        }
    }

    private fun getSeekPoint(
        sampleNumber: Long,
        offsetFromFirstFrame: Long,
    ): SeekPoint {
        val seekTimeUs = sampleNumber * C.MICROS_PER_SECOND / flacStreamMetadata.sampleRate
        val seekPosition = firstFrameOffset + offsetFromFirstFrame
        return SeekPoint(seekTimeUs, seekPosition)
    }
}
