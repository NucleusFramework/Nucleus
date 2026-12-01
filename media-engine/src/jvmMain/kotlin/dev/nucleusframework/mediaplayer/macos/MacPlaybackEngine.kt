package dev.nucleusframework.mediaplayer.macos

import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.desktop.DesktopVideoSink
import dev.nucleusframework.mediaplayer.desktop.FailedSession
import dev.nucleusframework.mediaplayer.desktop.HeaderProxy
import dev.nucleusframework.mediaplayer.desktop.NativePlaybackSession
import dev.nucleusframework.mediaplayer.desktop.NativeVideoTexture
import dev.nucleusframework.mediaplayer.desktop.toEngineUri
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener

/** macOS: AVPlayer, each frame drawn by Metal into an IOSurface that `TextureView` imports. */
internal class MacPlaybackEngine(
    private val videoSink: (() -> DesktopVideoSink)?,
) : PlaybackEngine {
    override fun open(
        uri: String,
        listener: SessionListener,
        headers: Map<String, String>,
    ): PlaybackSession {
        if (!MacMediaBridge.isLoaded) {
            return FailedSession.also {
                listener.onError(SessionErrorKind.Unknown, "nucleus_mediaplayer is not available")
            }
        }
        val session = MacMediaBridge.register { id -> MacPlaybackSession(id, listener, videoSink) }
        MacMediaBridge.nOpen(session.id, toEngineUri(MediaDownloads.storedUri(uri) ?: HeaderProxy.uriFor(uri, headers)))
        return session
    }
}

internal class MacPlaybackSession(
    id: Long,
    listener: SessionListener,
    videoSink: (() -> DesktopVideoSink)?,
) : NativePlaybackSession(id, listener, videoSink) {
    override fun play() = MacMediaBridge.nPlay(id)

    override fun pause() = MacMediaBridge.nPause(id)

    override fun seekTo(positionMs: Long) = MacMediaBridge.nSeek(id, positionMs)

    override fun setVolume(volume: Float) = MacMediaBridge.nSetVolume(id, volume)

    override fun setRate(rate: Float) = MacMediaBridge.nSetRate(id, rate)

    override val loopsNatively: Boolean get() = true

    override fun setLooping(looping: Boolean) = MacMediaBridge.nSetLooping(id, looping)

    override val positionMs: Long get() = MacMediaBridge.nPosition(id)

    override val displayedFrameMs: Long? get() = MacMediaBridge.nDisplayedFrame(id).takeIf { it >= 0 }

    override fun releaseNative() {
        // Synchronous on the session's queue: nothing is reported once it returns.
        MacMediaBridge.nRelease(id)
        MacMediaBridge.unregister(id)
    }

    // The source retains the surface itself, so the native side may drop it on a reallocation.
    fun onTexture(
        ioSurface: Long,
        width: Int,
        height: Int,
    ) = publishTexture(NativeVideoTexture.IOSurface(ioSurface, width, height))
}
