package dev.nucleusframework.mediaplayer.macos

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val logger = TaggedLogger("MacMediaBridge")

/**
 * JNI bridge to `libnucleus_mediaplayer.dylib` (AVPlayer + Metal, see `nucleus_mediaplayer_macos.m`).
 * Sessions are ids allocated here; the native side calls back through the static methods from each
 * session's serial dispatch queue.
 */
@Suppress("TooManyFunctions") // one per native entry point and callback
internal object MacMediaBridge {
    val isLoaded: Boolean =
        try {
            NativeLibraryLoader.load("nucleus_mediaplayer", MacMediaBridge::class.java)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            logger.e { "cannot load nucleus_mediaplayer: $e" }
            false
        }

    private val sessions = ConcurrentHashMap<Long, MacPlaybackSession>()
    private val nextId = AtomicLong(1)

    fun register(session: (Long) -> MacPlaybackSession): MacPlaybackSession =
        session(nextId.getAndIncrement()).also { sessions[it.id] = it }

    fun unregister(id: Long) {
        sessions.remove(id)
    }

    @JvmStatic external fun nOpen(
        id: Long,
        uri: String,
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
    fun onTexture(
        id: Long,
        ioSurface: Long,
        width: Int,
        height: Int,
    ) {
        sessions[id]?.onTexture(ioSurface, width, height)
    }

    @JvmStatic
    fun onFrame(id: Long) {
        sessions[id]?.onFrame()
    }
}
