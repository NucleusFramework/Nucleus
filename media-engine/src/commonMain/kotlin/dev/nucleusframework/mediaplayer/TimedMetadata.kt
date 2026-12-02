package dev.nucleusframework.mediaplayer

/**
 * A timed metadata event of the stream, delivered when playback reaches it
 * ([MediaPlaybackState.onTimedMetadata]): a DASH `EventStream` event, or an ID3 text frame of an
 * HLS stream ([ID3_SCHEME]; [value] is the frame id, `TXXX` for instance, [id] its description).
 *
 * @property schemeIdUri what kind of event it is, as the stream names it ([ID3_SCHEME] for ID3).
 * @property value the scheme's sub-type, or empty.
 * @property id the event's id within its stream, or empty.
 * @property data the event's message, as text (UTF-8).
 * @property presentationTimeMs when it starts, in the media's timeline.
 * @property durationMs how long it lasts, 0 when unknown.
 */
public data class TimedMetadata(
    val schemeIdUri: String,
    val value: String,
    val id: String,
    val data: String,
    val presentationTimeMs: Long,
    val durationMs: Long,
)

/** [TimedMetadata.schemeIdUri] of an ID3 frame (timed ID3 in HLS). */
public const val ID3_SCHEME: String = "id3"
