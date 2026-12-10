package dev.nucleusframework.mediaplayer.windows

import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.graalvm.annotations.NativeImageAccess.Member
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * JNI bridge to the sample renderer of `nucleus_mediaplayer.dll` (`sample_renderer_windows.cpp`):
 * Media Foundation decoder MFTs, a D3D11 video processor and a WASAPI stream for
 * [dev.nucleusframework.mediaplayer.engine.demuxed.DemuxedPlaybackSession]. The library is loaded
 * by [WindowsMediaBridge]. Renderers are ids allocated here; decoded frames come back from each
 * renderer's decoding thread.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one per native entry point and callback
@NativeImageAccess(jni = true, members = [Member.CONSTRUCTORS, Member.METHODS, Member.FIELDS])
internal object WindowsSampleBridge {
    private val renderers = ConcurrentHashMap<Long, WindowsSampleRenderer>()
    private val nextId = AtomicLong(1)

    fun register(renderer: (Long) -> WindowsSampleRenderer): WindowsSampleRenderer =
        renderer(nextId.getAndIncrement()).also { renderers[it.id] = it }

    fun unregister(id: Long) {
        renderers.remove(id)
    }

    @JvmStatic external fun nCreate(
        id: Long,
        withVideo: Boolean,
    ): Boolean

    /** Returns null when the track decodes, else why not. */
    @JvmStatic external fun nConfigureVideo(
        id: Long,
        codec: Int,
        width: Int,
        height: Int,
        parameterSets: Array<ByteArray>?,
        record: ByteArray?,
    ): String?

    /** Returns null when the track decodes, else why not. */
    @JvmStatic external fun nConfigureAudio(
        id: Long,
        codec: Int,
        sampleRate: Int,
        channels: Int,
        cookie: ByteArray?,
        delayFrames: Int,
    ): String?

    @JvmStatic external fun nDecodeVideo(
        id: Long,
        data: ByteArray,
        presentationUs: Long,
        keyFrame: Boolean,
        token: Long,
    )

    @JvmStatic external fun nFlushVideo(id: Long)

    @JvmStatic external fun nPresent(
        id: Long,
        frame: Long,
    )

    @JvmStatic external fun nReleaseFrame(frame: Long)

    @JvmStatic external fun nQueueAudio(
        id: Long,
        data: ByteArray,
        presentationUs: Long,
    )

    @JvmStatic external fun nFlushAudio(id: Long)

    @JvmStatic external fun nSetClock(
        id: Long,
        timeUs: Long,
        rate: Float,
    )

    @JvmStatic external fun nClock(id: Long): Long

    @JvmStatic external fun nSetVolume(
        id: Long,
        volume: Float,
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

    /** The RMS level after the effects in dBFS, NaN before any sound. */
    @JvmStatic external fun nOutputLevel(id: Long): Float

    /** The frame last presented: `[width, height, ARGB pixels…]`, or null. */
    @JvmStatic external fun nCaptureFrame(id: Long): IntArray?

    @JvmStatic external fun nRelease(id: Long)

    // ---- Called from native code ----

    /** [frame] is a native frame (an RGBA texture), handed back once through [nPresent] or [nReleaseFrame]. */
    @JvmStatic
    fun onFrameDecoded(
        id: Long,
        frame: Long,
        presentationUs: Long,
        token: Long,
    ) {
        val renderer = renderers[id]
        if (renderer == null) nReleaseFrame(frame) else renderer.onFrameDecoded(frame, presentationUs, token)
    }

    @JvmStatic
    fun onDecodeFailed(
        id: Long,
        token: Long,
        message: String,
    ) {
        renderers[id]?.onDecodeFailed(token, message)
    }

    @JvmStatic
    fun onTexture(
        id: Long,
        sharedHandle: Long,
        width: Int,
        height: Int,
    ) {
        renderers[id]?.onTexture(sharedHandle, width, height)
    }

    @JvmStatic
    fun onFrame(id: Long) {
        renderers[id]?.onFrame()
    }
}
