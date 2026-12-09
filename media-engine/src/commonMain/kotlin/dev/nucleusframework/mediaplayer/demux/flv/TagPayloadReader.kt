// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.flv.TagPayloadReader), Apache License 2.0.
// Left out: the UnsupportedFormatException subclass (ParserException is final here; readers throw
// ParserException.createForUnsupportedContainerFeature, which carries the same contentIsMalformed = false).
package dev.nucleusframework.mediaplayer.demux.flv

import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.TrackOutput

/** Extracts individual samples from FLV tags, preserving original order. */
internal abstract class TagPayloadReader(
    protected val output: TrackOutput,
) {
    /** Notifies the reader that a seek has occurred. */
    abstract fun seek()

    /**
     * Consumes payload data; returns whether a sample was output. [timeUs] is the timestamp of the
     * tag.
     */
    fun consume(
        data: ParsableByteArray,
        timeUs: Long,
    ): Boolean = parseHeader(data) && parsePayload(data, timeUs)

    /** Parses the tag header; returns whether the payload should be parsed. */
    protected abstract fun parseHeader(data: ParsableByteArray): Boolean

    /** Parses the tag payload; returns whether a sample was output. */
    protected abstract fun parsePayload(
        data: ParsableByteArray,
        timeUs: Long,
    ): Boolean
}
