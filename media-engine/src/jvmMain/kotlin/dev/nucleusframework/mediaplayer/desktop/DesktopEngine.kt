package dev.nucleusframework.mediaplayer.desktop

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.MediaPlaybackState
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.engine.demuxed.RoutingPlaybackEngine
import dev.nucleusframework.mediaplayer.linux.LinuxMediaBridge
import dev.nucleusframework.mediaplayer.linux.LinuxPlaybackEngine
import dev.nucleusframework.mediaplayer.macos.MacDemuxedEngine
import dev.nucleusframework.mediaplayer.macos.MacMediaBridge
import dev.nucleusframework.mediaplayer.macos.MacPlaybackEngine
import dev.nucleusframework.mediaplayer.windows.WindowsDemuxedEngine
import dev.nucleusframework.mediaplayer.windows.WindowsMediaBridge
import dev.nucleusframework.mediaplayer.windows.WindowsPlaybackEngine

/**
 * A desktop [MediaPlaybackState] whose sessions hand their video to a sink made by [videoSink]
 * (one per session, exposed as [MediaPlaybackState.videoOutput]). For `media-player`'s surface.
 */
@InternalMediaPlayerApi
public fun createDesktopPlaybackState(videoSink: () -> DesktopVideoSink): MediaPlaybackState =
    MediaPlaybackState(desktopEngine(videoSink))

/** Native sessions not yet released, all states together. For the leak checks of the desktop E2E. */
@InternalMediaPlayerApi
public fun liveNativeMediaSessions(): Int =
    when (Platform.Current) {
        Platform.Windows -> if (WindowsMediaBridge.isLoaded) WindowsMediaBridge.nLiveSessions() else 0
        Platform.MacOS -> if (MacMediaBridge.isLoaded) MacMediaBridge.nLiveSessions() else 0
        Platform.Linux -> if (LinuxMediaBridge.isLoaded) LinuxMediaBridge.nLiveSessions() else 0
        else -> 0
    }

/** The engine of the running OS. */
internal fun desktopEngine(videoSink: (() -> DesktopVideoSink)?): PlaybackEngine =
    when (Platform.Current) {
        Platform.Windows ->
            RoutingPlaybackEngine(
                WindowsPlaybackEngine(videoSink),
                WindowsDemuxedEngine(videoSink),
                DemuxedSources::routes,
            )
        Platform.MacOS ->
            RoutingPlaybackEngine(MacPlaybackEngine(videoSink), MacDemuxedEngine(videoSink), DemuxedSources::routes)
        Platform.Linux -> LinuxPlaybackEngine(videoSink)
        else -> UnsupportedEngine
    }

/** An OS with no engine yet: every open fails with a clear error instead of throwing. */
internal object UnsupportedEngine : PlaybackEngine {
    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession {
        listener.onError(SessionErrorKind.Unknown, "No media engine for ${Platform.Current}")
        return FailedSession
    }
}
