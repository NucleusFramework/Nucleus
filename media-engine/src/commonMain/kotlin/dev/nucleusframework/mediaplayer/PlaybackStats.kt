package dev.nucleusframework.mediaplayer

/**
 * What playback costs and how far it is ahead, since the media opened ([MediaPlaybackState.stats]).
 *
 * @property renderedFrames video frames shown.
 * @property droppedFrames video frames decoded too late and skipped.
 * @property bufferedAheadMs media loaded past the position, in milliseconds.
 */
public data class PlaybackStats(
    val renderedFrames: Long = 0,
    val droppedFrames: Long = 0,
    val bufferedAheadMs: Long = 0,
)
