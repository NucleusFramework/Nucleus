// Follows AndroidX Media3 1.10.1 NalUnitUtil.parseSpsNalUnitPayload (Apache License 2.0):
// the picture size and sample aspect ratio of an H.264 sequence parameter set.
package dev.nucleusframework.mediaplayer.demux

@Suppress("MagicNumber", "CyclomaticComplexMethod", "LongMethod")
internal object H264Sps {
    private val ASPECT_RATIO_IDC_VALUES =
        floatArrayOf(
            1f,
            1f,
            1.0909091f,
            0.90909094f,
            1.4545455f,
            1.2121212f,
            2.1818182f,
            1.8181819f,
            2.909091f,
            2.4242425f,
            1.6363636f,
            1.3636364f,
            1.939394f,
            1.6161616f,
            1.3333334f,
            1.5f,
            2f,
        )
    private const val EXTENDED_SAR = 0xFF

    /** Parses the SPS payload in [data] from [offset] (after the NAL header) to [limit]. */
    fun parse(
        data: ByteArray,
        offset: Int,
        limit: Int,
    ): NalUnitUtil.SpsData? =
        try {
            parseOrThrow(unescape(data, offset, limit))
        } catch (_: RuntimeException) {
            null
        }

    /** Removes the emulation prevention bytes (`00 00 03` → `00 00`). */
    private fun unescape(
        data: ByteArray,
        offset: Int,
        limit: Int,
    ): ByteArray {
        val out = ByteArray(limit - offset)
        var n = 0
        var zeros = 0
        for (i in offset until limit) {
            val b = data[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) {
                zeros = 0
                continue
            }
            zeros = if (b == 0) zeros + 1 else 0
            out[n++] = b.toByte()
        }
        return out.copyOf(n)
    }

    private fun parseOrThrow(payload: ByteArray): NalUnitUtil.SpsData {
        val bits = ExpGolombReader(payload)
        val profileIdc = bits.readBits(8)
        bits.readBits(16) // constraint flags, level_idc
        bits.readUe() // seq_parameter_set_id
        var chromaFormatIdc = 1
        var separateColourPlaneFlag = false
        if (profileIdc in HIGH_PROFILES) {
            chromaFormatIdc = bits.readUe()
            if (chromaFormatIdc == 3) separateColourPlaneFlag = bits.readBit()
            bits.readUe() // bit_depth_luma_minus8
            bits.readUe() // bit_depth_chroma_minus8
            bits.readBit() // qpprime_y_zero_transform_bypass_flag
            if (bits.readBit()) { // seq_scaling_matrix_present_flag
                val limit = if (chromaFormatIdc != 3) 8 else 12
                for (i in 0 until limit) {
                    if (bits.readBit()) skipScalingList(bits, if (i < 6) 16 else 64)
                }
            }
        }
        bits.readUe() // log2_max_frame_num_minus4
        val picOrderCountType = bits.readUe()
        if (picOrderCountType == 0) {
            bits.readUe() // log2_max_pic_order_cnt_lsb_minus4
        } else if (picOrderCountType == 1) {
            bits.readBit() // delta_pic_order_always_zero_flag
            bits.readSe() // offset_for_non_ref_pic
            bits.readSe() // offset_for_top_to_bottom_field
            val cycle = bits.readUe()
            repeat(cycle) { bits.readSe() }
        }
        bits.readUe() // max_num_ref_frames
        bits.readBit() // gaps_in_frame_num_value_allowed_flag
        val picWidthInMbs = bits.readUe() + 1
        val picHeightInMapUnits = bits.readUe() + 1
        val frameMbsOnlyFlag = bits.readBit()
        val frameHeightInMbs = (2 - if (frameMbsOnlyFlag) 1 else 0) * picHeightInMapUnits
        if (!frameMbsOnlyFlag) bits.readBit() // mb_adaptive_frame_field_flag
        bits.readBit() // direct_8x8_inference_flag
        var frameWidth = picWidthInMbs * 16
        var frameHeight = frameHeightInMbs * 16
        if (bits.readBit()) { // frame_cropping_flag
            val cropLeft = bits.readUe()
            val cropRight = bits.readUe()
            val cropTop = bits.readUe()
            val cropBottom = bits.readUe()
            val cropUnitX: Int
            val cropUnitY: Int
            if (chromaFormatIdc == 0 || separateColourPlaneFlag) {
                cropUnitX = 1
                cropUnitY = 2 - if (frameMbsOnlyFlag) 1 else 0
            } else {
                cropUnitX = if (chromaFormatIdc == 3) 1 else 2
                cropUnitY = (if (chromaFormatIdc == 1) 2 else 1) * (2 - if (frameMbsOnlyFlag) 1 else 0)
            }
            frameWidth -= (cropLeft + cropRight) * cropUnitX
            frameHeight -= (cropTop + cropBottom) * cropUnitY
        }
        var pixelWidthHeightRatio = 1f
        if (bits.readBit() && bits.readBit()) { // vui_parameters_present_flag, aspect_ratio_info_present_flag
            val aspectRatioIdc = bits.readBits(8)
            if (aspectRatioIdc == EXTENDED_SAR) {
                val sarWidth = bits.readBits(16)
                val sarHeight = bits.readBits(16)
                if (sarWidth != 0 && sarHeight != 0) pixelWidthHeightRatio = sarWidth.toFloat() / sarHeight
            } else if (aspectRatioIdc < ASPECT_RATIO_IDC_VALUES.size) {
                pixelWidthHeightRatio = ASPECT_RATIO_IDC_VALUES[aspectRatioIdc]
            }
        }
        return NalUnitUtil.SpsData(frameWidth, frameHeight, pixelWidthHeightRatio)
    }

    private fun skipScalingList(
        bits: ExpGolombReader,
        size: Int,
    ) {
        var lastScale = 8
        var nextScale = 8
        for (i in 0 until size) {
            if (nextScale != 0) {
                val deltaScale = bits.readSe()
                nextScale = (lastScale + deltaScale + 256) % 256
            }
            lastScale = if (nextScale == 0) lastScale else nextScale
        }
    }

    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    private class ExpGolombReader(
        data: ByteArray,
    ) {
        private val bits = ParsableBitArray(data)

        fun readBit(): Boolean = bits.readBit()

        fun readBits(n: Int): Int = bits.readBits(n)

        fun readUe(): Int {
            var leadingZeros = 0
            while (!bits.readBit()) leadingZeros++
            return (1 shl leadingZeros) - 1 + if (leadingZeros > 0) bits.readBits(leadingZeros) else 0
        }

        fun readSe(): Int {
            val codeNum = readUe()
            return (if (codeNum % 2 == 0) -1 else 1) * ((codeNum + 1) / 2)
        }
    }
}
