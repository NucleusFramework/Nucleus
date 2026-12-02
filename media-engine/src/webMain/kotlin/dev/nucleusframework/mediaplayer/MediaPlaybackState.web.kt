package dev.nucleusframework.mediaplayer

import dev.nucleusframework.mediaplayer.web.WebPlaybackEngine

/** Web: one HTML `<video>` element per session (it plays audio-only media as well). */
public actual fun createMediaPlaybackState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
    audioOnly: Boolean,
): MediaPlaybackState = MediaPlaybackState(if (audioOnly) WebPlaybackEngine.AudioOnly else WebPlaybackEngine.Video)
