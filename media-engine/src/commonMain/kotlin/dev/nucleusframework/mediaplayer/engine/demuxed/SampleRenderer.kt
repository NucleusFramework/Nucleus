package dev.nucleusframework.mediaplayer.engine.demuxed

import dev.nucleusframework.mediaplayer.EqualizerBand

/** The video codecs a [SampleRenderer] may be asked to decode. */
internal enum class VideoCodec {
    H264,
    HEVC,
    VP8,
    VP9,
    AV1,

    /** MPEG-4 Part 2 (DivX, Xvid); the codec record is its VOL header. */
    MPEG4,

    /** MPEG-2 video; the codec record is its sequence header. */
    MPEG2,

    /** VC-1 Advanced profile (`WVC1`); the codec record is its sequence header and entry point. */
    VC1,

    /** VC-1 Simple / Main profile (`WMV3`); the codec record is its 4-byte STRUCT_C. */
    WMV3,
}

/** The audio codecs a [SampleRenderer] may be asked to decode. */
internal enum class AudioCodec { AAC, MP3, OPUS, FLAC, VORBIS, AC3, EAC3, PCM_S16LE, PCM_S16BE, PCM_S24LE, PCM_F32LE }

/**
 * A video track as the platform decoder needs it.
 *
 * H.264 / H.265 samples reach [SampleRenderer.decodeVideo] with 4-byte big-endian NAL unit
 * lengths (AVCC / HVCC), whatever the container stored.
 */
internal class VideoTrackConfig(
    val codec: VideoCodec,
    val width: Int,
    val height: Int,
    /** H.264: SPS then PPS NAL units; H.265: VPS, SPS, PPS; without start codes. Empty otherwise. */
    val parameterSets: List<ByteArray>,
    /** The codec record the platform may need as-is (`vpcC` for VP9, `av1C` for AV1), or null. */
    val codecRecord: ByteArray?,
)

/** An audio track as the platform decoder needs it. */
internal class AudioTrackConfig(
    val codec: AudioCodec,
    val sampleRate: Int,
    val channels: Int,
    /**
     * The decoder's configuration: AAC AudioSpecificConfig, Opus `OpusHead`, FLAC `fLaC` + metadata
     * blocks, Vorbis identification + setup headers concatenated with Xiph lacing; null otherwise.
     */
    val magicCookie: ByteArray?,
    /** Frames the decoder outputs before the media starts (Opus pre-skip); trimmed at the start. */
    val encoderDelayFrames: Int,
)

/**
 * The platform half of [DemuxedPlaybackSession]: decoders, the audio output and the clock they
 * share, and the video output. The common session demuxes, schedules and decides; a renderer
 * only decodes, plays audio, keeps time and draws the frame it is handed.
 *
 * Threading: the session calls a renderer from one context at a time. Decoded frames come back
 * through [SampleRendererListener] from any thread.
 */
@Suppress("TooManyFunctions") // one call per capability
internal interface SampleRenderer {
    /**
     * Sets the video decoder up ([config] null: no video); returns null when it can decode the
     * track, else why not. Called before any video sample, again when the track changes.
     */
    fun configureVideo(config: VideoTrackConfig?): String?

    /** Same as [configureVideo], for the audio decoder and output. */
    fun configureAudio(config: AudioTrackConfig?): String?

    /**
     * Decodes one access unit, asynchronously. Its frame comes back through
     * [SampleRendererListener.onFrameDecoded] with [token]; [decodeOnly] frames may be dropped by
     * the decoder instead.
     */
    fun decodeVideo(
        data: ByteArray,
        presentationUs: Long,
        keyFrame: Boolean,
        token: Long,
    )

    /** Drops what the video decoder holds (a seek); frames already decoded may still arrive. */
    fun flushVideo()

    /** Shows [frame] (one handed to [SampleRendererListener.onFrameDecoded]) and frees it. */
    fun presentFrame(frame: Any)

    /** Frees [frame] without showing it. */
    fun releaseFrame(frame: Any)

    /**
     * Decodes [data] (one packet at [presentationUs]) and queues its sound for the clock time it
     * is at; synchronous.
     */
    fun queueAudio(
        data: ByteArray,
        presentationUs: Long,
    )

    /** Drops every queued sound (a seek). */
    fun flushAudio()

    /** Moves the clock to [timeUs] and runs it at [rate] (0 stops it). */
    fun setClock(
        timeUs: Long,
        rate: Float,
    )

    /** The clock's time in microseconds. */
    val clockUs: Long

    fun setVolume(volume: Float)

    fun setPreservesPitch(preserves: Boolean)

    fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    )

    /** RMS level of the audio output after the effects in dBFS, or null. */
    val outputLevelDb: Float?

    /** The frame last presented, read back at the video's size, or null; any thread. */
    fun captureFrame(): dev.nucleusframework.mediaplayer.VideoFrame? = null

    /** Frees everything; called once, after every other call. */
    fun release()
}

/** What a [SampleRenderer] reports. Any thread. */
internal interface SampleRendererListener {
    /** A frame of [SampleRenderer.decodeVideo] at [presentationUs]; [frame] is the renderer's own handle. */
    fun onFrameDecoded(
        frame: Any,
        presentationUs: Long,
        token: Long,
    )

    /** The decoder failed on [token]'s sample (it produced no frame for it). */
    fun onDecodeFailed(
        token: Long,
        message: String,
    )
}
