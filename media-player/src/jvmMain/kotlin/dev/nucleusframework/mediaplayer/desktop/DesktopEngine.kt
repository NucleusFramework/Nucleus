package dev.nucleusframework.mediaplayer.desktop

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.macos.MacPlaybackEngine
import dev.nucleusframework.mediaplayer.windows.WindowsPlaybackEngine

/** The engine of the running OS. */
internal fun desktopEngine(): PlaybackEngine =
    when (Platform.Current) {
        Platform.Windows -> WindowsPlaybackEngine
        Platform.MacOS -> MacPlaybackEngine
        else -> UnsupportedEngine
    }

/** An OS with no engine yet: every open fails with a clear error instead of throwing. */
internal object UnsupportedEngine : PlaybackEngine {
    override fun open(
        uri: String,
        listener: SessionListener,
    ): PlaybackSession {
        listener.onError(SessionErrorKind.Unknown, "No media engine for ${Platform.Current}")
        return FailedSession
    }
}
