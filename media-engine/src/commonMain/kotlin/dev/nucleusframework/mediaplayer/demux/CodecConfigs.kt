@file:Suppress("MagicNumber", "TooGenericExceptionCaught")

// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.AvcConfig, HevcConfig,
// androidx.media3.common.util.CodecSpecificDataUtil), Apache License 2.0. Reduced to what the
// players need: the parameter sets and the NAL unit length size; the picture size from the SPS
// where NalUnitUtil can read it.

package dev.nucleusframework.mediaplayer.demux

internal object CodecSpecificDataUtil {
    val NAL_START_CODE: ByteArray = byteArrayOf(0, 0, 0, 1)

    fun buildNalUnit(
        data: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray {
        val nalUnit = ByteArray(length + NAL_START_CODE.size)
        NAL_START_CODE.copyInto(nalUnit)
        data.copyInto(nalUnit, NAL_START_CODE.size, offset, offset + length)
        return nalUnit
    }
}

/** An H.264 decoder configuration record (`avcC`, ISO/IEC 14496-15). */
internal class AvcConfig(
    /** The SPSs then the PPSs, each as a NAL unit with a 4-byte start code. */
    val initializationData: List<ByteArray>,
    val nalUnitLengthFieldLength: Int,
    val width: Int,
    val height: Int,
    val pixelWidthHeightRatio: Float,
    val codecs: String?,
) {
    companion object {
        fun parse(data: ParsableByteArray): AvcConfig {
            try {
                data.skipBytes(4) // configurationVersion, profile, compatibility, level
                val nalUnitLengthFieldLength = (data.readUnsignedByte() and 0x3) + 1
                check(nalUnitLengthFieldLength != 3)
                val initializationData = ArrayList<ByteArray>()
                val numSequenceParameterSets = data.readUnsignedByte() and 0x1F
                repeat(numSequenceParameterSets) { initializationData += buildNalUnitForChild(data) }
                val numPictureParameterSets = data.readUnsignedByte()
                repeat(numPictureParameterSets) { initializationData += buildNalUnitForChild(data) }
                var width = Format.NO_VALUE
                var height = Format.NO_VALUE
                var pixelWidthHeightRatio = 1f
                var codecs: String? = null
                if (numSequenceParameterSets > 0) {
                    val sps = initializationData[0]
                    NalUnitUtil.parseSpsNalUnit(sps, CodecSpecificDataUtil.NAL_START_CODE.size, sps.size)?.let {
                        width = it.width
                        height = it.height
                        pixelWidthHeightRatio = it.pixelWidthHeightRatio
                    }
                    if (sps.size >= 8) {
                        codecs =
                            "avc1." +
                            listOf(sps[5], sps[6], sps[7]).joinToString("") {
                                (it.toInt() and 0xFF).toString(16).padStart(2, '0').uppercase()
                            }
                    }
                }
                return AvcConfig(
                    initializationData,
                    nalUnitLengthFieldLength,
                    width,
                    height,
                    pixelWidthHeightRatio,
                    codecs,
                )
            } catch (e: IndexOutOfBoundsException) {
                throw ParserException.createForMalformedContainer("Error parsing AVC config", e)
            }
        }

        private fun buildNalUnitForChild(data: ParsableByteArray): ByteArray {
            val length = data.readUnsignedShort()
            val offset = data.getPosition()
            data.skipBytes(length)
            return CodecSpecificDataUtil.buildNalUnit(data.data, offset, length)
        }
    }
}

/** An H.265 decoder configuration record (`hvcC`, ISO/IEC 14496-15). */
internal class HevcConfig(
    /** One buffer: every VPS, SPS and PPS as NAL units with 4-byte start codes (Media3's layout). */
    val initializationData: List<ByteArray>,
    val nalUnitLengthFieldLength: Int,
    val width: Int,
    val height: Int,
    val pixelWidthHeightRatio: Float,
    val codecs: String?,
) {
    companion object {
        fun parse(data: ParsableByteArray): HevcConfig {
            try {
                data.skipBytes(21) // Skip to the NAL unit length size field.
                val lengthSizeMinusOne = data.readUnsignedByte() and 0x03
                // Calculate the combined size of all VPS/SPS/PPS bitstreams.
                val numberOfArrays = data.readUnsignedByte()
                var csdLength = 0
                val csdStartPosition = data.getPosition()
                repeat(numberOfArrays) {
                    data.skipBytes(1) // completeness (1), reserved (1), nal_unit_type (6)
                    val numberOfNalUnits = data.readUnsignedShort()
                    repeat(numberOfNalUnits) {
                        val nalUnitLength = data.readUnsignedShort()
                        csdLength += 4 + nalUnitLength // Start code and NAL unit.
                        data.skipBytes(nalUnitLength)
                    }
                }
                // Concatenate the codec-specific data into a single buffer.
                data.setPosition(csdStartPosition)
                val buffer = ByteArray(csdLength)
                var bufferPosition = 0
                repeat(numberOfArrays) {
                    data.skipBytes(1)
                    val numberOfNalUnits = data.readUnsignedShort()
                    repeat(numberOfNalUnits) {
                        val nalUnitLength = data.readUnsignedShort()
                        CodecSpecificDataUtil.NAL_START_CODE.copyInto(buffer, bufferPosition)
                        bufferPosition += 4
                        data.data.copyInto(
                            buffer,
                            bufferPosition,
                            data.getPosition(),
                            data.getPosition() + nalUnitLength,
                        )
                        bufferPosition += nalUnitLength
                        data.skipBytes(nalUnitLength)
                    }
                }
                val initializationData = if (csdLength == 0) emptyList() else listOf(buffer)
                return HevcConfig(
                    initializationData,
                    lengthSizeMinusOne + 1,
                    Format.NO_VALUE,
                    Format.NO_VALUE,
                    1f,
                    null,
                )
            } catch (e: IndexOutOfBoundsException) {
                throw ParserException.createForMalformedContainer("Error parsing HEVC config", e)
            }
        }
    }
}

/**
 * Media3's `NalUnitUtil`, the part the configs need. [parseSpsNalUnit] reads an H.264 SPS's
 * picture size (crop applied) and sample aspect ratio; null when it cannot.
 */
internal object NalUnitUtil {
    class SpsData(
        val width: Int,
        val height: Int,
        val pixelWidthHeightRatio: Float,
    )

    fun parseSpsNalUnit(
        nalData: ByteArray,
        nalOffset: Int,
        nalLimit: Int,
    ): SpsData? = H264Sps.parse(nalData, nalOffset + 1, nalLimit)

    /** Annex B start code positions: the NAL unit following each `00 00 01` / `00 00 00 01`. */
    fun splitAnnexB(data: ByteArray): List<IntRange> {
        val units = ArrayList<IntRange>()
        var i = 0
        var start = -1
        while (i + 2 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                if (start >= 0) {
                    var end = i
                    while (end > start && data[end - 1].toInt() == 0) end--
                    units += start until end
                }
                start = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (start >= 0 && start <= data.size) units += start until data.size
        return units
    }
}
