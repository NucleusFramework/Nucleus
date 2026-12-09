package dev.nucleusframework.mediaplayer.macos

import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.desktop.DesktopVideoSink
import dev.nucleusframework.mediaplayer.desktop.NativeVideoTexture
import dev.nucleusframework.mediaplayer.engine.demuxed.AudioTrackConfig
import dev.nucleusframework.mediaplayer.engine.demuxed.SampleRenderer
import dev.nucleusframework.mediaplayer.engine.demuxed.SampleRendererListener
import dev.nucleusframework.mediaplayer.engine.demuxed.VideoTrackConfig

/** [SampleRenderer] over [MacSampleBridge]; frames are drawn into an IOSurface handed to [sink]. */
@Suppress("TooManyFunctions") // one per SampleRenderer call
internal class MacSampleRenderer private constructor(
    val id: Long,
    private val listener: SampleRendererListener,
    private val sink: DesktopVideoSink?,
) : SampleRenderer {
    @Volatile private var released = false

    override fun configureVideo(config: VideoTrackConfig?): String? =
        MacSampleBridge.nConfigureVideo(
            id,
            config?.codec?.ordinal ?: -1,
            config?.width ?: 0,
            config?.height ?: 0,
            config?.parameterSets?.toTypedArray(),
            config?.codecRecord,
        )

    override fun configureAudio(config: AudioTrackConfig?): String? =
        MacSampleBridge.nConfigureAudio(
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
    ) = MacSampleBridge.nDecodeVideo(id, data, presentationUs, keyFrame, token)

    override fun flushVideo() = MacSampleBridge.nFlushVideo(id)

    override fun presentFrame(frame: Any) = MacSampleBridge.nPresent(id, frame as Long)

    override fun releaseFrame(frame: Any) = MacSampleBridge.nReleaseFrame(frame as Long)

    override fun queueAudio(
        data: ByteArray,
        presentationUs: Long,
    ) = MacSampleBridge.nQueueAudio(id, data, presentationUs)

    override fun flushAudio() = MacSampleBridge.nFlushAudio(id)

    override fun setClock(
        timeUs: Long,
        rate: Float,
    ) = MacSampleBridge.nSetClock(id, timeUs, rate)

    override val clockUs: Long get() = MacSampleBridge.nClock(id)

    override fun setVolume(volume: Float) = MacSampleBridge.nSetVolume(id, volume)

    override fun setPreservesPitch(preserves: Boolean) = MacSampleBridge.nSetPreservesPitch(id, preserves)

    override fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) = MacSampleBridge.nSetAudioEffects(
        id,
        loudnessGainDb,
        FloatArray(bands.size) { bands[it].frequencyHz },
        FloatArray(bands.size) { bands[it].gainDb },
    )

    override val outputLevelDb: Float? get() = MacSampleBridge.nOutputLevel(id).takeUnless { it.isNaN() }

    override fun release() {
        if (released) return
        released = true
        MacSampleBridge.nRelease(id)
        MacSampleBridge.unregister(id)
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

    // Called on the control context, inside nPresent: the sink retains the surface itself.
    fun onTexture(
        ioSurface: Long,
        width: Int,
        height: Int,
    ) {
        if (!released) sink?.onTexture(NativeVideoTexture.IOSurface(ioSurface, width, height))
    }

    fun onFrame() {
        if (!released) sink?.onFrame()
    }

    companion object {
        fun create(
            listener: SampleRendererListener,
            sink: DesktopVideoSink?,
        ): MacSampleRenderer =
            MacSampleBridge.register { id -> MacSampleRenderer(id, listener, sink) }.also {
                MacSampleBridge.nCreate(it.id, sink != null)
            }
    }
}
