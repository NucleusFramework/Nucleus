package dev.nucleusframework.mediaplayer.windows

import dev.nucleusframework.mediaplayer.desktop.DesktopVideoOutput
import dev.nucleusframework.mediaplayer.desktop.toEngineUri
import dev.nucleusframework.mediaplayer.engine.MediaInfo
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

/** A session that never opened: every command is a no-op. */
internal object FailedSession : PlaybackSession {
    override fun play() = Unit

    override fun pause() = Unit

    override fun seekTo(positionMs: Long) = Unit

    override fun setVolume(volume: Float) = Unit

    override fun setRate(rate: Float) = Unit

    override val positionMs: Long get() = 0L

    override fun release() = Unit
}

internal class WindowsPlaybackSession(
    val id: Long,
    private val listener: SessionListener,
) : PlaybackSession {
    @Volatile
    private var released = false

    override val videoOutput: DesktopVideoOutput = DesktopVideoOutput()

    override fun play() = WindowsMediaBridge.nPlay(id)

    override fun pause() = WindowsMediaBridge.nPause(id)

    override fun seekTo(positionMs: Long) = WindowsMediaBridge.nSeek(id, positionMs)

    override fun setVolume(volume: Float) = WindowsMediaBridge.nSetVolume(id, volume)

    override fun setRate(rate: Float) = WindowsMediaBridge.nSetRate(id, rate)

    override val loopsNatively: Boolean get() = true

    override fun setLooping(looping: Boolean) = WindowsMediaBridge.nSetLooping(id, looping)

    override val positionMs: Long get() = WindowsMediaBridge.nPosition(id)

    override val displayedFrameMs: Long? get() = WindowsMediaBridge.nDisplayedFrame(id).takeIf { it >= 0 }

    override fun release() {
        if (released) return
        released = true
        // Native release joins the render thread and shuts the engine down; it reports nothing afterwards.
        WindowsMediaBridge.nRelease(id)
        WindowsMediaBridge.unregister(id)
        videoOutput.source = null
    }

    @Suppress("LongParameterList")
    fun onReady(
        durationMs: Long,
        width: Int,
        height: Int,
        hasVideo: Boolean,
        hasAudio: Boolean,
        mimeType: String?,
        bitrate: Long,
        frameRate: Float,
        audioChannels: Int,
        audioSampleRate: Int,
    ) {
        if (released) return
        listener.onReady(
            MediaInfo(
                durationMs = durationMs,
                width = width,
                height = height,
                hasVideo = hasVideo,
                hasAudio = hasAudio,
                mimeType = mimeType,
                bitrate = bitrate.takeIf { it > 0 },
                frameRate = frameRate.takeIf { it > 0f },
                audioChannels = audioChannels.takeIf { it > 0 },
                audioSampleRate = audioSampleRate.takeIf { it > 0 },
            ),
        )
    }

    fun onEvent(
        type: Int,
        value: Long,
    ) {
        if (released) return
        when (type) {
            WindowsMediaBridge.EV_BUFFERING_ON -> listener.onBuffering(true)
            WindowsMediaBridge.EV_BUFFERING_OFF -> listener.onBuffering(false)
            WindowsMediaBridge.EV_SEEKED -> listener.onSeekCompleted(value)
            WindowsMediaBridge.EV_ENDED -> listener.onEnded()
            WindowsMediaBridge.EV_LOOPED -> listener.onLooped()
            WindowsMediaBridge.EV_VIDEO_SIZE -> listener.onVideoSize((value ushr Int.SIZE_BITS).toInt(), value.toInt())
        }
    }

    fun onError(
        kind: Int,
        message: String,
    ) {
        if (released) return
        listener.onError(SessionErrorKind.entries.getOrElse(kind) { SessionErrorKind.Unknown }, message)
    }

    fun onTexture(
        sharedHandle: Long,
        width: Int,
        height: Int,
    ) {
        if (released) return
        videoOutput.source = nucleusD3D11SharedTextureSource(sharedHandle, width, height)
    }

    fun onFrame() {
        if (!released) videoOutput.controller.markFrameAvailable()
    }
}
