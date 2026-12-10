// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.ogg.OggSeeker), Apache License 2.0.
// Nothing left out.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.SeekMap

/**
 * Seeks in an Ogg stream, directly or progressively. Works with a [SeekMap] that captures the
 * queried position and starts the seek with an initial estimated position.
 */
internal interface OggSeeker {
    /**
     * A [SeekMap] giving an initial estimated position for progressive seeking, or the final position
     * for direct seeking; null until [read] returned -1.
     */
    fun createSeekMap(): SeekMap?

    /** Starts a seek to [targetGranule]. */
    fun startSeek(targetGranule: Long)

    /**
     * Reads from [input] to build the [SeekMap] or to continue a seek. Returns a non-negative
     * position to read from next, -(currentGranule + 2) when a progressive seek completed, or -1
     * otherwise.
     */
    fun read(input: ExtractorInput): Long
}
