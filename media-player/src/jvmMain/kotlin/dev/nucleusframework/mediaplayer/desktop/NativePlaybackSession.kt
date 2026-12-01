package dev.nucleusframework.mediaplayer.desktop

import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.window.tao.TextureViewSource

/**
 * Event codes the desktop natives report through `onEvent` (`mediaplayer_windows.cpp`,
 * `nucleus_mediaplayer_macos.m`).
 */
internal object NativeMediaEvents {
    const val BUFFERING_ON = 1
    const val BUFFERING_OFF = 2
    const val SEEKED = 3
    const val ENDED = 4
    const val VIDEO_SIZE = 5
    const val LOOPED = 6
}

/**
 * A desktop session backed by a native engine addressed by [id]: the JNI callbacks every desktop
 * native shares (ready, events, errors, texture, frame), turned into [SessionListener] events. A
 * platform only supplies the commands and the [TextureViewSource] its native texture becomes.
 */
internal abstract class NativePlaybackSession(
    val id: Long,
    private val listener: SessionListener,
) : PlaybackSession {
    @Volatile
    protected var released: Boolean = false
        private set

    override val videoOutput: DesktopVideoOutput = DesktopVideoOutput()

    /** Frees the native session; nothing is reported once it returns. Called once. */
    protected abstract fun releaseNative()

    override fun release() {
        if (released) return
        released = true
        releaseNative()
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
            NativeMediaEvents.BUFFERING_ON -> listener.onBuffering(true)
            NativeMediaEvents.BUFFERING_OFF -> listener.onBuffering(false)
            NativeMediaEvents.SEEKED -> listener.onSeekCompleted(value)
            NativeMediaEvents.ENDED -> listener.onEnded()
            NativeMediaEvents.LOOPED -> listener.onLooped()
            NativeMediaEvents.VIDEO_SIZE -> listener.onVideoSize((value ushr Int.SIZE_BITS).toInt(), value.toInt())
        }
    }

    fun onError(
        kind: Int,
        message: String,
    ) {
        if (released) return
        listener.onError(SessionErrorKind.entries.getOrElse(kind) { SessionErrorKind.Unknown }, message)
    }

    /** The native side (re)allocated the texture it decodes into. */
    fun publishSource(source: () -> TextureViewSource) {
        if (released) return
        videoOutput.source = source()
    }

    fun onFrame() {
        if (!released) videoOutput.controller.markFrameAvailable()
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
