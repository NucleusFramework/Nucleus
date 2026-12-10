package dev.nucleusframework.mediaplayer.windows

import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.VideoFrame
import dev.nucleusframework.mediaplayer.desktop.DesktopVideoSink
import dev.nucleusframework.mediaplayer.desktop.NativeVideoTexture
import dev.nucleusframework.mediaplayer.engine.demuxed.AudioTrackConfig
import dev.nucleusframework.mediaplayer.engine.demuxed.SampleRenderer
import dev.nucleusframework.mediaplayer.engine.demuxed.SampleRendererListener
import dev.nucleusframework.mediaplayer.engine.demuxed.VideoTrackConfig

/** [SampleRenderer] over [WindowsSampleBridge]; frames are copied into a shared D3D11 texture handed to [sink]. */
@Suppress("TooManyFunctions") // one per SampleRenderer call
internal class WindowsSampleRenderer private constructor(
    val id: Long,
    private val listener: SampleRendererListener,
    private val sink: DesktopVideoSink?,
) : SampleRenderer {
    @Volatile private var released = false

    override fun configureVideo(config: VideoTrackConfig?): String? =
        WindowsSampleBridge.nConfigureVideo(
            id,
            config?.codec?.ordinal ?: -1,
            config?.width ?: 0,
            config?.height ?: 0,
            config?.parameterSets?.toTypedArray(),
            config?.codecRecord,
        )

    override fun configureAudio(config: AudioTrackConfig?): String? =
        WindowsSampleBridge.nConfigureAudio(
            id,
            config?.codec?.ordinal ?: -1,
            config?.sampleRate ?: 0,
            config?.channels ?: 0,
            config?.magicCookie,
            config?.encoderDelayFrames ?: 0,
        )

    override fun decodeVideo(
        data: ByteArray,
        presentationUs: Long,
        keyFrame: Boolean,
        token: Long,
    ) = WindowsSampleBridge.nDecodeVideo(id, data, presentationUs, keyFrame, token)

    override fun flushVideo() = WindowsSampleBridge.nFlushVideo(id)

    override fun presentFrame(frame: Any) = WindowsSampleBridge.nPresent(id, frame as Long)

    override fun releaseFrame(frame: Any) = WindowsSampleBridge.nReleaseFrame(frame as Long)

    override fun queueAudio(
        data: ByteArray,
        presentationUs: Long,
    ) = WindowsSampleBridge.nQueueAudio(id, data, presentationUs)

    override fun flushAudio() = WindowsSampleBridge.nFlushAudio(id)

    override fun setClock(
        timeUs: Long,
        rate: Float,
    ) = WindowsSampleBridge.nSetClock(id, timeUs, rate)

    override val clockUs: Long get() = WindowsSampleBridge.nClock(id)

    override fun setVolume(volume: Float) = WindowsSampleBridge.nSetVolume(id, volume)

    override fun setPreservesPitch(preserves: Boolean) = WindowsSampleBridge.nSetPreservesPitch(id, preserves)

    override fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) = WindowsSampleBridge.nSetAudioEffects(
        id,
        loudnessGainDb,
        FloatArray(bands.size) { bands[it].frequencyHz },
        FloatArray(bands.size) { bands[it].gainDb },
    )

    override val outputLevelDb: Float? get() = WindowsSampleBridge.nOutputLevel(id).takeUnless { it.isNaN() }

    override fun captureFrame(): VideoFrame? =
        if (released) null else WindowsSampleBridge.nCaptureFrame(id)?.toVideoFrame()

    override fun release() {
        if (released) return
        released = true
        WindowsSampleBridge.nRelease(id)
        WindowsSampleBridge.unregister(id)
        sink?.onTexture(null)
    }

    fun onFrameDecoded(
        frame: Long,
        presentationUs: Long,
        token: Long,
    ) = listener.onFrameDecoded(frame, presentationUs, token)

    fun onDecodeFailed(
        token: Long,
        message: String,
    ) = listener.onDecodeFailed(token, message)

    // Called on the control context, inside nPresent.
    fun onTexture(
        sharedHandle: Long,
        width: Int,
        height: Int,
    ) {
        if (!released) sink?.onTexture(NativeVideoTexture.D3D11Shared(sharedHandle, width, height))
    }

    fun onFrame() {
        if (!released) sink?.onFrame()
    }

    companion object {
        fun create(
            listener: SampleRendererListener,
            sink: DesktopVideoSink?,
        ): WindowsSampleRenderer =
            WindowsSampleBridge.register { id -> WindowsSampleRenderer(id, listener, sink) }.also {
                WindowsSampleBridge.nCreate(it.id, sink != null)
            }
    }
}
