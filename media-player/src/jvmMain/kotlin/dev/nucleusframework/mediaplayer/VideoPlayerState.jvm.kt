package dev.nucleusframework.mediaplayer

import dev.nucleusframework.mediaplayer.desktop.desktopEngine

/** Creates the desktop player: Media Foundation, AVFoundation or GStreamer depending on the OS. */
public actual fun createVideoPlayerState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
): VideoPlayerState = DefaultVideoPlayerState(desktopEngine())
