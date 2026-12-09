// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.mkv.EbmlReader), Apache License 2.0.
// Nothing was left out.
package dev.nucleusframework.mediaplayer.demux.mkv

import dev.nucleusframework.mediaplayer.demux.ExtractorInput

/**
 * Event-driven EBML reader that delivers events to an [EbmlProcessor].
 *
 * EBML can be summarized as a binary XML format somewhat similar to Google's Protocol Buffers.
 * It was originally designed for the Matroska container format.
 */
internal interface EbmlReader {
    /** Initializes the reader to deliver events to [processor]. */
    fun init(processor: EbmlProcessor)

    /** Resets the state of the reader; subsequent reads start from a top-level element. */
    fun reset()

    /**
     * Reads from [input], invoking an event callback if possible. Returns whether it may be called
     * again: false once the end of the input was reached.
     */
    fun read(input: ExtractorInput): Boolean
}
