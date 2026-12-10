package dev.nucleusframework.mediaplayer.windows

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.graalvm.annotations.NativeImageAccess.Member
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import java.util.concurrent.ConcurrentHashMap

private val logger = TaggedLogger("WindowsMediaBridge")

/**
 * JNI bridge to `nucleus_mediaplayer.dll` (IMFMediaEngine, see `mediaplayer_windows.cpp`).
 * Sessions are ids allocated here; the native side calls back through the static methods,
 * from Media Foundation's worker threads and from each session's render thread.
 */
@Suppress("TooManyFunctions") // one per native entry point and callback
@NativeImageAccess(jni = true, members = [Member.CONSTRUCTORS, Member.METHODS, Member.FIELDS])
internal object WindowsMediaBridge {
    val isLoaded: Boolean =
        try {
            NativeLibraryLoader.load("nucleus_mediaplayer", WindowsMediaBridge::class.java)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            logger.e { "cannot load nucleus_mediaplayer: $e" }
            false
        }

    private val sessions = ConcurrentHashMap<Long, WindowsPlaybackSession>()
    private var nextId = 1L

    @Synchronized
    fun register(session: (Long) -> WindowsPlaybackSession): WindowsPlaybackSession {
        val id = nextId++
        return session(id).also { sessions[id] = it }
    }

    fun unregister(id: Long) {
        sessions.remove(id)
    }

    /** [audioOnly]: no picture is shown, so its stream is not decoded at all. */
    @JvmStatic external fun nOpen(
        id: Long,
        uri: String,
        audioOnly: Boolean,
    ): Boolean

    @JvmStatic external fun nPlay(id: Long)

    @JvmStatic external fun nPause(id: Long)

    @JvmStatic external fun nSeek(
        id: Long,
        positionMs: Long,
    )

    @JvmStatic external fun nSetVolume(
        id: Long,
        volume: Float,
    )

    @JvmStatic external fun nSetRate(
        id: Long,
        rate: Float,
    )

    @JvmStatic external fun nSetLooping(
        id: Long,
        looping: Boolean,
    )

    @JvmStatic external fun nPosition(id: Long): Long

    /** The session's audio effect: a gain of [gainDb] and a peaking filter per ([hz], [db]) band. */
    @JvmStatic external fun nSetAudioEffects(
        id: Long,
        gainDb: Float,
        hz: FloatArray,
        db: FloatArray,
    )

    /** The RMS level after the session's audio effect, in dBFS; NaN when not measured. */
    @JvmStatic external fun nOutputLevel(id: Long): Float

    /** The frame containing [positionMs] of [uri]: width, height, then ARGB pixels; null when unreadable. */
    @JvmStatic external fun nThumbnail(
        uri: String,
        positionMs: Long,
    ): IntArray?

    /** Frames transferred, frames the engine dropped, ms buffered past the position; null when released. */
    @JvmStatic external fun nStats(id: Long): LongArray?

    @JvmStatic external fun nBufferedRanges(id: Long): DoubleArray?

    /** Start of the frame last presented, in ms rounded up, or -1. */
    @JvmStatic external fun nDisplayedFrame(id: Long): Long

    /** "a:<stream>": that audio stream. */
    @JvmStatic external fun nSelectTrack(
        id: Long,
        track: String,
    )

    /** 0 audio, 1 video, 2 text. */
    @JvmStatic external fun nClearTrackSelection(
        id: Long,
        type: Int,
    )

    /** A live stream's seekable window start, in ms, or -1. */
    @JvmStatic external fun nSeekableStart(id: Long): Long

    /** A live stream's seekable window end (the live edge), in ms, or -1. */
    @JvmStatic external fun nSeekableEnd(id: Long): Long

    @JvmStatic external fun nRelease(id: Long)

    /** Sessions the native side still holds; the torture's leak oracle. */
    @JvmStatic external fun nLiveSessions(): Int

    /** The codecs of [uri]'s streams with no decoder on this machine; null when the source cannot be read. */
    @JvmStatic external fun nMissingCodecs(uri: String): Array<String>?

    /** Whether the machine decodes [codec] (a `CodecError.codec` name); true for a codec it does not know. */
    @JvmStatic external fun nHasCodec(codec: String): Boolean

    /** Opens [uri] with its registered handler (`ShellExecuteW`); whether it started. */
    @JvmStatic external fun nOpenUri(uri: String): Boolean

    /** The frame on screen: `[width, height, ARGB pixels…]`, or null. */
    @JvmStatic external fun nCaptureFrame(id: Long): IntArray?

    // ---- Called from native code ----

    @JvmStatic
    @Suppress("LongParameterList")
    fun onReady(
        id: Long,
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
        sessions[id]?.onReady(
            durationMs,
            width,
            height,
            hasVideo,
            hasAudio,
            mimeType,
            bitrate,
            frameRate,
            audioChannels,
            audioSampleRate,
        )
    }

    @JvmStatic
    fun onEvent(
        id: Long,
        type: Int,
        value: Long,
    ) {
        sessions[id]?.onEvent(type, value)
    }

    @JvmStatic
    fun onError(
        id: Long,
        kind: Int,
        message: String,
    ) {
        sessions[id]?.onError(kind, message)
    }

    @JvmStatic
    fun onTexture(
        id: Long,
        sharedHandle: Long,
        width: Int,
        height: Int,
    ) {
        sessions[id]?.onTexture(sharedHandle, width, height)
    }

    @JvmStatic
    fun onFrame(id: Long) {
        sessions[id]?.onFrame()
    }

    @JvmStatic
    fun onTracks(
        id: Long,
        encoded: String,
    ) {
        sessions[id]?.onTracks(encoded)
    }
}
