package dev.nucleusframework.mediaplayer

/** Creates the web player, backed by an HTML video element. */
public actual fun createVideoPlayerState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
): VideoPlayerState = DefaultVideoPlayerState(createMediaPlaybackState(audioMode, cacheConfig))
