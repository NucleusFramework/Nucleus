package dev.nucleusframework.mediaplayer.linux

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.graalvm.annotations.NativeImageAccess.Member
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val logger = TaggedLogger("LinuxMediaBridge")

/**
 * JNI bridge to `libnucleus_mediaplayer.so` (GStreamer playbin3 + a GL / DMA-BUF video output, see
 * `nucleus_mediaplayer_linux.c`). Sessions are ids allocated here; the native side calls back
 * through the static methods from each session's bus thread and GStreamer's streaming threads.
 */
@Suppress("TooManyFunctions") // one per native entry point and callback
@NativeImageAccess(jni = true, members = [Member.CONSTRUCTORS, Member.METHODS, Member.FIELDS])
internal object LinuxMediaBridge {
    val isLoaded: Boolean =
        try {
            NativeLibraryLoader.load("nucleus_mediaplayer", LinuxMediaBridge::class.java) &&
                nInit().also { if (!it) logger.e { "GStreamer 1.20+ with playbin3 is required for media playback" } }
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            // UnsatisfiedLinkError: GStreamer (libgstreamer-1.0, -plugins-base) is not installed.
            logger.e { "cannot load nucleus_mediaplayer (is GStreamer installed?): $e" }
            false
        }.also { loaded ->
            if (loaded) nGpuUnavailableReason()?.let { logger.w { "video frames go through system memory: $it" } }
        }

    private val sessions = ConcurrentHashMap<Long, LinuxPlaybackSession>()
    private val nextId = AtomicLong(1)

    fun register(session: (Long) -> LinuxPlaybackSession): LinuxPlaybackSession =
        session(nextId.getAndIncrement()).also { sessions[it.id] = it }

    fun unregister(id: Long) {
        sessions.remove(id)
    }

    /** Initialises GStreamer; false without it or without playbin3. */
    @JvmStatic external fun nInit(): Boolean

    /** Why frames cannot stay on the GPU (no render node, no EGL DMA-BUF import), or null. */
    @JvmStatic external fun nGpuUnavailableReason(): String?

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

    @JvmStatic external fun nSetSeekMode(
        id: Long,
        closestSync: Boolean,
    )

    @JvmStatic external fun nSetPreservesPitch(
        id: Long,
        preserves: Boolean,
    )

    @JvmStatic external fun nSetAudioEffects(
        id: Long,
        gainDb: Float,
        bandHz: FloatArray,
        bandDb: FloatArray,
    )

    /** The RMS level after the effects in dBFS, NaN before an effect is asked for. */
    @JvmStatic external fun nOutputLevel(id: Long): Float

    /** Frames shown, frames dropped, media buffered ahead (ms). */
    @JvmStatic external fun nStats(id: Long): LongArray?

    @JvmStatic external fun nBufferedRanges(id: Long): DoubleArray?

    @JvmStatic external fun nSeekableStart(id: Long): Long

    @JvmStatic external fun nSeekableEnd(id: Long): Long

    /** The video variants of an adaptive stream, read from its manifest: the `v:<i>` tracks. */
    @JvmStatic external fun nSetVariants(
        id: Long,
        widths: IntArray,
        heights: IntArray,
        bitrates: LongArray,
    )

    /** A DASH `EventStream` event of the manifest, delivered when playback reaches [startMs]. */
    @JvmStatic
    @Suppress("LongParameterList")
    external fun nAddTimedMetadata(
        id: Long,
        scheme: String?,
        value: String?,
        eventId: String?,
        data: String?,
        startMs: Long,
        durationMs: Long,
    )

    @JvmStatic external fun nSelectTrack(
        id: Long,
        trackId: String,
    )

    /** [type]: 0 audio, 1 video, 2 text. */
    @JvmStatic external fun nClearTrackSelection(
        id: Long,
        type: Int,
    )

    /** The frame of [uri] containing [positionMs]: width, height, then ARGB pixels; null when unreadable. */
    @JvmStatic external fun nThumbnail(
        uri: String,
        positionMs: Long,
    ): IntArray?

    @JvmStatic external fun nPosition(id: Long): Long

    /** Start of the frame last drawn, in ms rounded up, or -1. */
    @JvmStatic external fun nDisplayedFrame(id: Long): Long

    @JvmStatic external fun nRelease(id: Long)

    /** Sessions the native side still holds; the torture's leak oracle. */
    @JvmStatic external fun nLiveSessions(): Int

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
    @Suppress("LongParameterList")
    fun onTexture(
        id: Long,
        fd: Int,
        width: Int,
        height: Int,
        stride: Int,
        fourcc: Int,
        offset: Int,
        modifier: Long,
    ) {
        sessions[id]?.onTexture(fd, width, height, stride, fourcc, offset, modifier)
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

    @JvmStatic
    fun onCues(
        id: Long,
        encoded: String,
    ) {
        // Cues of a Pango markup stream come behind a marker; the session reads StyledCueCodec.
        sessions[id]?.onCues(PangoMarkup.toCodec(encoded))
    }

    /** A timed metadata event playback reached: an ID3 frame of the stream, or a DASH event. */
    @JvmStatic
    @Suppress("LongParameterList")
    fun onTimedMetadata(
        id: Long,
        scheme: String?,
        value: String?,
        eventId: String?,
        data: String?,
        startMs: Long,
        durationMs: Long,
    ) {
        sessions[id]?.onTimedMetadata(scheme, value, eventId, data, startMs, durationMs)
    }
}
