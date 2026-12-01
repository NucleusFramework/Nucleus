package dev.nucleusframework.mediaplayer.windows

import dev.nucleusframework.mediaplayer.desktop.FailedSession
import dev.nucleusframework.mediaplayer.desktop.NativePlaybackSession
import dev.nucleusframework.mediaplayer.desktop.toEngineUri
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.window.tao.nucleusD3D11SharedTextureSource

/** Windows: Media Foundation's media engine, frames handed to `TextureView` as shared D3D11 textures. */
internal object WindowsPlaybackEngine : PlaybackEngine {
    override fun open(
        uri: String,
        listener: SessionListener,
    ): PlaybackSession {
        if (!WindowsMediaBridge.isLoaded) {
            return FailedSession.also {
                listener.onError(
                    SessionErrorKind.Unknown,
                    "nucleus_mediaplayer is not available",
                )
            }
        }
        val session = WindowsMediaBridge.register { id -> WindowsPlaybackSession(id, listener) }
        WindowsMediaBridge.nOpen(session.id, toEngineUri(uri))
        return session
    }
}

internal class WindowsPlaybackSession(
    id: Long,
    listener: SessionListener,
) : NativePlaybackSession(id, listener) {
    override fun play() = WindowsMediaBridge.nPlay(id)

    override fun pause() = WindowsMediaBridge.nPause(id)

    override fun seekTo(positionMs: Long) = WindowsMediaBridge.nSeek(id, positionMs)

    override fun setVolume(volume: Float) = WindowsMediaBridge.nSetVolume(id, volume)

    override fun setRate(rate: Float) = WindowsMediaBridge.nSetRate(id, rate)

    override val loopsNatively: Boolean get() = true

    override fun setLooping(looping: Boolean) = WindowsMediaBridge.nSetLooping(id, looping)

    override val positionMs: Long get() = WindowsMediaBridge.nPosition(id)

    override val displayedFrameMs: Long? get() = WindowsMediaBridge.nDisplayedFrame(id).takeIf { it >= 0 }

    override fun releaseNative() {
        // Native release joins the render thread and shuts the engine down; it reports nothing afterwards.
        WindowsMediaBridge.nRelease(id)
        WindowsMediaBridge.unregister(id)
    }

    fun onTexture(
        sharedHandle: Long,
        width: Int,
        height: Int,
    ) = publishSource { nucleusD3D11SharedTextureSource(sharedHandle, width, height) }
}
