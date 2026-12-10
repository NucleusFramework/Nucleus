package dev.nucleusframework.mediaplayer

/**
 * What playback costs and how far it is ahead, since the media opened ([MediaPlaybackState.stats]).
 *
 * @property renderedFrames video frames shown.
 * @property droppedFrames video frames decoded too late and skipped.
 * @property bufferedAheadMs media loaded past the position, in milliseconds.
 * @property bytesReceived bytes of the media read over the network (segments, playlists, ranges of
 *   a file); 0 for a local file, or where the engine cannot count them.
 * @property downloadBitsPerSecond the estimated download speed, in bits per second: the median of
 *   the recent transfers weighted by their size (Media3's `DefaultBandwidthMeter` rule, the same
 *   on every platform); 0 until a transfer finished.
 */
@OptIn(ExperimentalVersionOverloading::class)
public data class PlaybackStats(
    val renderedFrames: Long = 0,
    val droppedFrames: Long = 0,
    val bufferedAheadMs: Long = 0,
    @IntroducedAt("3.1") val bytesReceived: Long = 0,
    @IntroducedAt("3.1") val downloadBitsPerSecond: Long = 0,
)
