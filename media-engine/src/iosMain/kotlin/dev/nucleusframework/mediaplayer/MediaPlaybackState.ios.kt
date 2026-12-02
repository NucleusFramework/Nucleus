package dev.nucleusframework.mediaplayer

import dev.nucleusframework.mediaplayer.ios.IosPlaybackEngine
import dev.nucleusframework.mediaplayer.ios.IosVideoOutput
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem

/** iOS: AVPlayer. */
public actual fun createMediaPlaybackState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
    audioOnly: Boolean,
): MediaPlaybackState = MediaPlaybackState(IosPlaybackEngine(audioMode, cacheConfig, audioOnly = audioOnly))

/**
 * [createMediaPlaybackState] that hands every `AVPlayerItem` it opens to [onItem] before the item's
 * `AVPlayer` exists. For the iOS conformance runner, which attaches its own
 * `AVPlayerItemVideoOutput` there: one added to an item already playing under an `AVPlayerLayer`
 * stops the item's clock.
 */
@InternalMediaPlayerApi
public fun createInstrumentedMediaPlaybackState(
    audioMode: AudioMode = AudioMode(),
    onItem: (AVPlayerItem) -> Unit,
): MediaPlaybackState = MediaPlaybackState(IosPlaybackEngine(audioMode, CacheConfig(), onItem))

/** The `AVPlayer` of the current session, or null. For the iOS conformance runner. */
@InternalMediaPlayerApi
public val MediaPlaybackState.avPlayer: AVPlayer?
    get() = (videoOutput as? IosVideoOutput)?.player
