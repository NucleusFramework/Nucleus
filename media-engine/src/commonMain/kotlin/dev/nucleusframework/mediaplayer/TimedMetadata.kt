package dev.nucleusframework.mediaplayer

/**
 * A timed metadata event of the stream (a DASH `EventStream` event), delivered when playback
 * reaches it ([MediaPlaybackState.onTimedMetadata]).
 *
 * @property schemeIdUri what kind of event it is, as the stream names it.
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
