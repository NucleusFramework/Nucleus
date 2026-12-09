// Ported from AndroidX Media3 1.10.1 (androidx.media3.common.Format, Metadata), Apache License
// 2.0, reduced to the fields the ported extractors set and the players read.
package dev.nucleusframework.mediaplayer.demux

/** Opaque metadata entries of a track (Vorbis comments, FLV script data): kept, not interpreted. */
internal class Metadata(
    val entries: List<Any>,
) {
    constructor(vararg entries: Any) : this(entries.toList())
}

/** A track's format, as an extractor describes it. */
@Suppress("LongParameterList")
internal class Format private constructor(
    val id: String?,
    val label: String?,
    val language: String?,
    val selectionFlags: Int,
    val averageBitrate: Int,
    val peakBitrate: Int,
    val codecs: String?,
    val metadata: Metadata?,
    val containerMimeType: String?,
    val sampleMimeType: String?,
    val maxInputSize: Int,
    /** Codec configuration: Media3's layout (e.g. H.264 SPS then PPS with start codes, Opus header + delays). */
    val initializationData: List<ByteArray>,
    val width: Int,
    val height: Int,
    val frameRate: Float,
    val rotationDegrees: Int,
    val pixelWidthHeightRatio: Float,
    val stereoMode: Int,
    val channelCount: Int,
    val sampleRate: Int,
    val pcmEncoding: Int,
    val encoderDelay: Int,
    val encoderPadding: Int,
) {
    fun buildUpon(): Builder = Builder(this)

    override fun toString(): String =
        "Format($id, $label, $containerMimeType, $sampleMimeType, $codecs, $averageBitrate, $language, " +
            "[$width, $height, $frameRate], [$channelCount, $sampleRate])"

    /** Media3's `Format.Builder`. Unknown setters of the original (DRM, colour, HDR) are accepted and ignored. */
    @Suppress("TooManyFunctions")
    class Builder() {
        private var id: String? = null
        private var label: String? = null
        private var language: String? = null
        private var selectionFlags = 0
        private var averageBitrate = NO_VALUE
        private var peakBitrate = NO_VALUE
        private var codecs: String? = null
        private var metadata: Metadata? = null
        private var containerMimeType: String? = null
        private var sampleMimeType: String? = null
        private var maxInputSize = NO_VALUE
        private var initializationData: List<ByteArray> = emptyList()
        private var width = NO_VALUE
        private var height = NO_VALUE
        private var frameRate = NO_VALUE.toFloat()
        private var rotationDegrees = 0
        private var pixelWidthHeightRatio = 1f
        private var stereoMode = NO_VALUE
        private var channelCount = NO_VALUE
        private var sampleRate = NO_VALUE
        private var pcmEncoding = NO_VALUE
        private var encoderDelay = 0
        private var encoderPadding = 0

        internal constructor(format: Format) : this() {
            id = format.id
            label = format.label
            language = format.language
            selectionFlags = format.selectionFlags
            averageBitrate = format.averageBitrate
            peakBitrate = format.peakBitrate
            codecs = format.codecs
            metadata = format.metadata
            containerMimeType = format.containerMimeType
            sampleMimeType = format.sampleMimeType
            maxInputSize = format.maxInputSize
            initializationData = format.initializationData
            width = format.width
            height = format.height
            frameRate = format.frameRate
            rotationDegrees = format.rotationDegrees
            pixelWidthHeightRatio = format.pixelWidthHeightRatio
            stereoMode = format.stereoMode
            channelCount = format.channelCount
            sampleRate = format.sampleRate
            pcmEncoding = format.pcmEncoding
            encoderDelay = format.encoderDelay
            encoderPadding = format.encoderPadding
        }

        fun setId(id: String?) = apply { this.id = id }

        fun setId(id: Int) = apply { this.id = id.toString() }

        fun setLabel(label: String?) = apply { this.label = label }

        fun setLanguage(language: String?) = apply { this.language = language }

        fun setSelectionFlags(flags: Int) = apply { selectionFlags = flags }

        fun setAverageBitrate(bitrate: Int) = apply { averageBitrate = bitrate }

        fun setPeakBitrate(bitrate: Int) = apply { peakBitrate = bitrate }

        fun setCodecs(codecs: String?) = apply { this.codecs = codecs }

        fun setMetadata(metadata: Metadata?) = apply { this.metadata = metadata }

        fun setContainerMimeType(mimeType: String?) = apply { containerMimeType = mimeType }

        fun setSampleMimeType(mimeType: String?) = apply { sampleMimeType = mimeType }

        fun setMaxInputSize(size: Int) = apply { maxInputSize = size }

        fun setInitializationData(data: List<ByteArray>?) = apply { initializationData = data ?: emptyList() }

        fun setWidth(width: Int) = apply { this.width = width }

        fun setHeight(height: Int) = apply { this.height = height }

        fun setFrameRate(rate: Float) = apply { frameRate = rate }

        fun setRotationDegrees(degrees: Int) = apply { rotationDegrees = degrees }

        fun setPixelWidthHeightRatio(ratio: Float) = apply { pixelWidthHeightRatio = ratio }

        fun setStereoMode(mode: Int) = apply { stereoMode = mode }

        fun setChannelCount(count: Int) = apply { channelCount = count }

        fun setSampleRate(rate: Int) = apply { sampleRate = rate }

        fun setPcmEncoding(encoding: Int) = apply { pcmEncoding = encoding }

        fun setEncoderDelay(delay: Int) = apply { encoderDelay = delay }

        fun setEncoderPadding(padding: Int) = apply { encoderPadding = padding }

        @Suppress("UNUSED_PARAMETER")
        fun setDrmInitData(drmInitData: Any?) = this

        @Suppress("UNUSED_PARAMETER")
        fun setColorInfo(colorInfo: Any?) = this

        @Suppress("UNUSED_PARAMETER")
        fun setProjectionData(data: ByteArray?) = this

        fun build(): Format =
            Format(
                id,
                label,
                language,
                selectionFlags,
                averageBitrate,
                peakBitrate,
                codecs,
                metadata,
                containerMimeType,
                sampleMimeType,
                maxInputSize,
                initializationData,
                width,
                height,
                frameRate,
                rotationDegrees,
                pixelWidthHeightRatio,
                stereoMode,
                channelCount,
                sampleRate,
                pcmEncoding,
                encoderDelay,
                encoderPadding,
            )
    }

    companion object {
        const val NO_VALUE: Int = -1
        const val OFFSET_SAMPLE_RELATIVE: Long = Long.MAX_VALUE
    }
}
