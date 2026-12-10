package dev.nucleusframework.mediaplayer.desktop

import dev.nucleusframework.mediaplayer.BufferedRange
import dev.nucleusframework.mediaplayer.ID3_SCHEME
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TimedMetadata
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.subtitle.StyledCueCodec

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

/** Reads the optional JNI entry point for interleaved start/end pairs in seconds. */
internal class NativeBufferedRanges(
    private val readPairs: (Long) -> DoubleArray?,
) {
    private var linked = true

    fun read(id: Long): List<BufferedRange>? {
        if (!linked) return null
        val pairs =
            try {
                readPairs(id)
            } catch (_: UnsatisfiedLinkError) {
                // A packaged app can load an older native library from its configured library path.
                linked = false
                null
            } ?: return null
        return List(pairs.size / 2) { i -> BufferedRange(pairs[2 * i], pairs[2 * i + 1]) }
    }
}

/**
 * A desktop session backed by a native engine addressed by [id]: the JNI callbacks every desktop
 * native shares (ready, events, errors, texture, frame), turned into [SessionListener] events. A
 * platform only supplies the commands and the [NativeVideoTexture] its native texture is.
 */
internal abstract class NativePlaybackSession(
    val id: Long,
    protected val listener: SessionListener,
    videoSink: (() -> DesktopVideoSink)?,
    readBufferedPairs: (Long) -> DoubleArray?,
) : PlaybackSession {
    private val nativeBufferedRanges = NativeBufferedRanges(readBufferedPairs)

    @Volatile
    protected var released: Boolean = false
        private set

    override val videoOutput: DesktopVideoSink? = videoSink?.invoke()

    final override val bufferedRanges: List<BufferedRange>? get() = nativeBufferedRanges.read(id)

    /** Frees the native session; nothing is reported once it returns. Called once. */
    protected abstract fun releaseNative()

    override fun release() {
        if (released) return
        released = true
        releaseNative()
        videoOutput?.onTexture(null)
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

    open fun onError(
        kind: Int,
        message: String,
    ) {
        if (released) return
        listener.onError(SessionErrorKind.entries.getOrElse(kind) { SessionErrorKind.Unknown }, message)
    }

    /** The native side (re)allocated the texture it decodes into. */
    fun publishTexture(texture: NativeVideoTexture) {
        if (released) return
        videoOutput?.onTexture(texture)
    }

    fun onFrame() {
        if (!released) videoOutput?.onFrame()
    }

    /** Tracks, one per line: id ("v:…", "a:…", "t:…"), label, language, width, height, bitrate, selected. */
    fun onTracks(encoded: String) {
        if (released) return
        listener.onTracks(
            encoded.lines().filter { it.isNotBlank() }.mapNotNull { line ->
                val f = line.split('\t')
                if (f.size < TRACK_FIELDS) return@mapNotNull null
                MediaTrack(
                    id = f[0],
                    type =
                        when (f[0].substringBefore(':')) {
                            "v" -> TrackType.VIDEO
                            "a" -> TrackType.AUDIO
                            else -> TrackType.TEXT
                        },
                    label = f[1].ifEmpty { null },
                    language = f[2].ifEmpty { null },
                    width = f[3].toIntOrNull() ?: 0,
                    height = f[4].toIntOrNull() ?: 0,
                    bitrate = f[5].toIntOrNull() ?: 0,
                    selected = f[6] == "1",
                )
            },
        )
    }

    /** An ID3 frame of the stream ([ID3_SCHEME]) reached by playback, at [presentationTimeMs]. */
    fun onId3(
        frameId: String,
        description: String,
        text: String,
        presentationTimeMs: Long,
    ) {
        if (released) return
        listener.onTimedMetadata(TimedMetadata(ID3_SCHEME, frameId, description, text, presentationTimeMs, 0L))
    }

    /** A timed metadata event of the stream reached by playback. */
    @Suppress("LongParameterList")
    fun onTimedMetadata(
        scheme: String?,
        value: String?,
        id: String?,
        data: String?,
        presentationTimeMs: Long,
        durationMs: Long,
    ) {
        if (released) return
        listener.onTimedMetadata(
            TimedMetadata(
                scheme.orEmpty(),
                value.orEmpty(),
                id.orEmpty(),
                data.orEmpty(),
                presentationTimeMs,
                durationMs,
            ),
        )
    }

    /** The active cues' text, split by U+0001. */
    fun onCues(encoded: String) {
        if (!released) listener.onStyledCues(StyledCueCodec.decode(encoded))
    }
}

private const val TRACK_FIELDS = 7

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
