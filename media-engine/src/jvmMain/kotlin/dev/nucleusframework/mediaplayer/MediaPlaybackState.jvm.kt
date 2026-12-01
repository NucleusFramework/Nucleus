package dev.nucleusframework.mediaplayer

import dev.nucleusframework.mediaplayer.desktop.desktopEngine

/** Desktop: Media Foundation on Windows, AVFoundation on macOS; the audio and the transport, no video sink. */
public actual fun createMediaPlaybackState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
    audioOnly: Boolean,
): MediaPlaybackState = MediaPlaybackState(desktopEngine(null))
