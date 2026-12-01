package dev.nucleusframework.mediaplayer

import dev.nucleusframework.mediaplayer.web.WebPlaybackEngine

/** Creates the web player, backed by an HTML video element. */
public actual fun createVideoPlayerState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
): VideoPlayerState = DefaultVideoPlayerState(WebPlaybackEngine)
