package dev.nucleusframework.mediaplayer

import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.demuxed.RoutingPlaybackEngine
import dev.nucleusframework.mediaplayer.ios.IosDemuxedEngine
import dev.nucleusframework.mediaplayer.ios.IosDemuxedSources
import dev.nucleusframework.mediaplayer.ios.IosPlaybackEngine
import dev.nucleusframework.mediaplayer.ios.IosSampleVideoOutput
import dev.nucleusframework.mediaplayer.ios.IosVideoOutput
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem

/** iOS: AVPlayer, and the demuxed engine for the containers it refuses (Matroska / WebM, Ogg, FLV). */
public actual fun createMediaPlaybackState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
    audioOnly: Boolean,
): MediaPlaybackState =
    MediaPlaybackState(
        iosEngine(IosPlaybackEngine(audioMode, cacheConfig, audioOnly = audioOnly), audioMode, audioOnly),
    )

/**
 * [createMediaPlaybackState] that hands every `AVPlayerItem` it opens to [onItem] before the item's
 * `AVPlayer` exists. For the iOS conformance runner, which attaches its own
 * `AVPlayerItemVideoOutput` there: one added to an item already playing under an `AVPlayerLayer`
 * stops the item's clock. Demuxed sessions have no item: see [sampleVideoOutput].
 */
@InternalMediaPlayerApi
public fun createInstrumentedMediaPlaybackState(
    audioMode: AudioMode = AudioMode(),
    onItem: (AVPlayerItem) -> Unit,
): MediaPlaybackState =
    MediaPlaybackState(iosEngine(IosPlaybackEngine(audioMode, CacheConfig(), onItem), audioMode, false))

private fun iosEngine(
    primary: IosPlaybackEngine,
    audioMode: AudioMode,
    audioOnly: Boolean,
): PlaybackEngine = RoutingPlaybackEngine(primary, IosDemuxedEngine(audioMode, audioOnly), IosDemuxedSources::routes)

/** The `AVPlayer` of the current session, or null. For the iOS conformance runner. */
@InternalMediaPlayerApi
public val MediaPlaybackState.avPlayer: AVPlayer?
    get() = (videoOutput as? IosVideoOutput)?.player

/** The video output of the current session when it is a demuxed one (Matroska / WebM, Ogg, FLV), or null. */
@InternalMediaPlayerApi
public val MediaPlaybackState.sampleVideoOutput: IosSampleVideoOutput?
    get() = videoOutput as? IosSampleVideoOutput
