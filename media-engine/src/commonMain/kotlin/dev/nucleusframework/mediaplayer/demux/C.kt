// Ported from AndroidX Media3 1.10.1 (androidx.media3.common.C, MimeTypes, ParserException),
// Apache License 2.0. Only what the ported extractors use is kept.
package dev.nucleusframework.mediaplayer.demux

/** Constants shared by the extractors (Media3's `C`). */
internal object C {
    const val TIME_UNSET: Long = Long.MIN_VALUE + 1
    const val TIME_END_OF_SOURCE: Long = Long.MIN_VALUE
    const val LENGTH_UNSET: Long = -1L
    const val INDEX_UNSET: Int = -1
    const val POSITION_UNSET: Long = -1L

    const val MICROS_PER_SECOND: Long = 1_000_000L
    const val NANOS_PER_SECOND: Long = 1_000_000_000L
    const val MILLIS_PER_SECOND: Long = 1_000L

    const val RESULT_END_OF_INPUT: Int = -1
    const val RESULT_MAX_LENGTH_EXCEEDED: Int = -2
    const val RESULT_NOTHING_READ: Int = -3

    const val BUFFER_FLAG_KEY_FRAME: Int = 1
    const val BUFFER_FLAG_END_OF_STREAM: Int = 4
    const val BUFFER_FLAG_FIRST_SAMPLE: Int = 1 shl 27
    const val BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA: Int = 1 shl 28
    const val BUFFER_FLAG_LAST_SAMPLE: Int = 1 shl 29
    const val BUFFER_FLAG_ENCRYPTED: Int = 1 shl 30

    const val TRACK_TYPE_UNKNOWN: Int = -1
    const val TRACK_TYPE_DEFAULT: Int = 0
    const val TRACK_TYPE_AUDIO: Int = 1
    const val TRACK_TYPE_VIDEO: Int = 2
    const val TRACK_TYPE_TEXT: Int = 3
    const val TRACK_TYPE_IMAGE: Int = 4
    const val TRACK_TYPE_METADATA: Int = 5

    const val SELECTION_FLAG_DEFAULT: Int = 1
    const val SELECTION_FLAG_FORCED: Int = 1 shl 1

    const val ENCODING_INVALID: Int = 0
    const val ENCODING_PCM_8BIT: Int = 3
    const val ENCODING_PCM_16BIT: Int = 2
    const val ENCODING_PCM_16BIT_BIG_ENDIAN: Int = 0x10000000
    const val ENCODING_PCM_24BIT: Int = 21
    const val ENCODING_PCM_24BIT_BIG_ENDIAN: Int = 0x50000000
    const val ENCODING_PCM_32BIT: Int = 22
    const val ENCODING_PCM_32BIT_BIG_ENDIAN: Int = 0x60000000
    const val ENCODING_PCM_FLOAT: Int = 4

    const val STEREO_MODE_MONO: Int = 0
    const val STEREO_MODE_TOP_BOTTOM: Int = 1
    const val STEREO_MODE_LEFT_RIGHT: Int = 2
    const val STEREO_MODE_STEREO_MESH: Int = 3

    const val CRYPTO_MODE_UNENCRYPTED: Int = 0
    const val CRYPTO_MODE_AES_CTR: Int = 1
}

/** MIME types of the ported extractors (Media3's `MimeTypes`). */
internal object MimeTypes {
    const val VIDEO_MATROSKA = "video/x-matroska"
    const val VIDEO_WEBM = "video/webm"
    const val VIDEO_FLV = "video/x-flv"
    const val AUDIO_MATROSKA = "audio/x-matroska"
    const val AUDIO_WEBM = "audio/webm"
    const val AUDIO_OGG = "audio/ogg"

    const val VIDEO_H263 = "video/3gpp"
    const val VIDEO_H264 = "video/avc"
    const val VIDEO_H265 = "video/hevc"
    const val VIDEO_VP8 = "video/x-vnd.on2.vp8"
    const val VIDEO_VP9 = "video/x-vnd.on2.vp9"
    const val VIDEO_AV1 = "video/av01"
    const val VIDEO_MP4V = "video/mp4v-es"
    const val VIDEO_MPEG = "video/mpeg"
    const val VIDEO_MPEG2 = "video/mpeg2"
    const val VIDEO_VC1 = "video/wvc1"
    const val VIDEO_DOLBY_VISION = "video/dolby-vision"
    const val VIDEO_THEORA = "video/theora"
    const val VIDEO_UNKNOWN = "video/x-unknown"

    const val AUDIO_AAC = "audio/mp4a-latm"
    const val AUDIO_MPEG = "audio/mpeg"
    const val AUDIO_MPEG_L1 = "audio/mpeg-L1"
    const val AUDIO_MPEG_L2 = "audio/mpeg-L2"
    const val AUDIO_RAW = "audio/raw"
    const val AUDIO_ALAW = "audio/g711-alaw"
    const val AUDIO_MLAW = "audio/g711-mlaw"
    const val AUDIO_AC3 = "audio/ac3"
    const val AUDIO_E_AC3 = "audio/eac3"
    const val AUDIO_TRUEHD = "audio/true-hd"
    const val AUDIO_DTS = "audio/vnd.dts"
    const val AUDIO_DTS_HD = "audio/vnd.dts.hd"
    const val AUDIO_DTS_EXPRESS = "audio/vnd.dts.hd;profile=lbr"
    const val AUDIO_VORBIS = "audio/vorbis"
    const val AUDIO_OPUS = "audio/opus"
    const val AUDIO_FLAC = "audio/flac"
    const val AUDIO_ALAC = "audio/alac"
    const val AUDIO_UNKNOWN = "audio/x-unknown"

    const val TEXT_VTT = "text/vtt"
    const val TEXT_SSA = "text/x-ssa"
    const val APPLICATION_SUBRIP = "application/x-subrip"
    const val APPLICATION_VOBSUB = "application/vobsub"
    const val APPLICATION_PGS = "application/pgs"
    const val APPLICATION_DVBSUBS = "application/dvbsubs"
    const val APPLICATION_MEDIA3_CUES = "application/x-media3-cues"
}

/**
 * An I/O failure of a [DataReader] or an extractor. Common code has no `java.io.IOException`; the
 * platform readers wrap theirs in it.
 */
internal open class IOException(
    message: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/** The input ended before the bytes asked for. */
internal class EOFException(
    message: String? = null,
) : IOException(message)

/** The media could not be parsed (Media3's `ParserException`). */
internal class ParserException(
    message: String?,
    cause: Throwable? = null,
    /** Whether the content is malformed, as opposed to unsupported. */
    val contentIsMalformed: Boolean,
) : IOException(message, cause) {
    companion object {
        fun createForMalformedContainer(
            message: String?,
            cause: Throwable? = null,
        ): ParserException = ParserException(message, cause, contentIsMalformed = true)

        fun createForUnsupportedContainerFeature(message: String?): ParserException =
            ParserException(message, null, contentIsMalformed = false)

        fun createForMalformedDataOfUnknownType(
            message: String?,
            cause: Throwable? = null,
        ): ParserException = ParserException(message, cause, contentIsMalformed = true)
    }
}

/** Media3's `Util` helpers used by the extractors. */
internal object DemuxUtil {
    fun scaleLargeTimestamp(
        timestamp: Long,
        multiplier: Long,
        divisor: Long,
    ): Long =
        when {
            divisor >= multiplier && divisor % multiplier == 0L -> timestamp / (divisor / multiplier)
            divisor < multiplier && multiplier % divisor == 0L -> timestamp * (multiplier / divisor)
            else -> (timestamp.toDouble() * (multiplier.toDouble() / divisor.toDouble())).toLong()
        }

    fun constrainValue(
        value: Int,
        min: Int,
        max: Int,
    ): Int = value.coerceIn(min, max)

    fun constrainValue(
        value: Long,
        min: Long,
        max: Long,
    ): Long = value.coerceIn(min, max)

    /** `java.util.Arrays.binarySearch` for common code (`LongArray.binarySearch` is JVM-only). */
    private fun binarySearch(
        array: LongArray,
        value: Long,
    ): Int {
        var low = 0
        var high = array.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val midValue = array[mid]
            when {
                midValue < value -> low = mid + 1
                midValue > value -> high = mid - 1
                else -> return mid
            }
        }
        return -(low + 1)
    }

    /** Index of the largest element `<= value` (or `< value` when not [inclusive]); -1 or 0 when none. */
    fun binarySearchFloor(
        array: LongArray,
        value: Long,
        inclusive: Boolean,
        stayInBounds: Boolean,
    ): Int {
        var index = binarySearch(array, value)
        if (index < 0) {
            index = -(index + 2)
        } else {
            while (index + 1 < array.size && array[index + 1] == value) index++
            if (!inclusive) {
                while (index >= 0 && array[index] == value) index--
            } else {
                // The first of equal values, as Media3 does.
                while (index > 0 && array[index - 1] == value) index--
            }
        }
        return if (stayInBounds) maxOf(0, index) else index
    }

    /**
     * `java.util.Arrays.binarySearch` for common code (the stdlib's `LongArray.binarySearch` is
     * JVM-only): the index of [value], else `-(insertion point) - 1`.
     */
    private fun LongArray.binarySearch(value: Long): Int {
        var low = 0
        var high = size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val midValue = this[mid]
            when {
                midValue < value -> low = mid + 1
                midValue > value -> high = mid - 1
                else -> return mid
            }
        }
        return -(low + 1)
    }

    fun binarySearchCeil(
        array: LongArray,
        value: Long,
        inclusive: Boolean,
        stayInBounds: Boolean,
    ): Int {
        var index = binarySearch(array, value)
        if (index < 0) {
            index = index.inv()
        } else {
            while (index > 0 && array[index - 1] == value) index--
            if (!inclusive) {
                while (index < array.size && array[index] == value) index++
            }
        }
        return if (stayInBounds) minOf(array.size - 1, index) else index
    }

    fun msToUs(timeMs: Long): Long = if (timeMs == C.TIME_UNSET || timeMs == C.TIME_END_OF_SOURCE) timeMs else timeMs * 1000

    fun usToMs(timeUs: Long): Long = if (timeUs == C.TIME_UNSET || timeUs == C.TIME_END_OF_SOURCE) timeUs else timeUs / 1000

    fun getPcmFrameSize(
        pcmEncoding: Int,
        channelCount: Int,
    ): Int =
        channelCount *
            when (pcmEncoding) {
                C.ENCODING_PCM_8BIT -> 1
                C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 2
                C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 3
                C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 4
                else -> throw IllegalArgumentException("encoding $pcmEncoding")
            }

    fun getPcmEncoding(bitDepth: Int): Int =
        when (bitDepth) {
            8 -> C.ENCODING_PCM_8BIT
            16 -> C.ENCODING_PCM_16BIT
            24 -> C.ENCODING_PCM_24BIT
            32 -> C.ENCODING_PCM_32BIT
            else -> C.ENCODING_INVALID
        }

    fun ceilDivide(
        numerator: Long,
        denominator: Long,
    ): Long = (numerator + denominator - 1) / denominator

    fun getUtf8Bytes(value: String): ByteArray = value.encodeToByteArray()

    fun fromUtf8Bytes(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size,
    ): String = bytes.decodeToString(offset, offset + length)
}
