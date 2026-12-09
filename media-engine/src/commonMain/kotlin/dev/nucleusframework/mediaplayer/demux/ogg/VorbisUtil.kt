// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.VorbisUtil, and the VorbisComment
// metadata entry), Apache License 2.0. Left out: the Android channel layout mapping and the ESDS
// CSD parser (unused by Ogg); METADATA_BLOCK_PICTURE is kept as an undecoded comment rather than
// a PictureFrame.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.Metadata
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.ParserException
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlin.math.floor
import kotlin.math.pow

/** A Vorbis comment (`KEY=value`), one entry of a track's [Metadata]. */
internal data class VorbisComment(
    val key: String,
    val value: String,
)

/** Media3's `Metadata.copyWithAppendedEntriesFrom`: this metadata's entries, then [other]'s. */
internal fun Metadata.copyWithAppendedEntriesFrom(other: Metadata?): Metadata =
    if (other == null) this else Metadata(entries + other.entries)

/** Utility methods for parsing Vorbis streams. */
@Suppress("MagicNumber", "TooManyFunctions")
internal object VorbisUtil {
    private val logger = TaggedLogger("VorbisUtil")

    /** Vorbis comment header. */
    class CommentHeader(
        val vendor: String,
        val comments: Array<String>,
        val length: Int,
    )

    /** Vorbis identification header (https://www.xiph.org/vorbis/doc/Vorbis_I_spec.html#x1-630004.2.2). */
    class VorbisIdHeader(
        val version: Int,
        val channels: Int,
        val sampleRate: Int,
        val bitrateMaximum: Int,
        val bitrateNominal: Int,
        val bitrateMinimum: Int,
        val blockSize0: Int,
        val blockSize1: Int,
        val framingFlag: Boolean,
        /** The raw header: codec initialization data #1. */
        val data: ByteArray,
    )

    /** Vorbis setup header modes (https://www.xiph.org/vorbis/doc/Vorbis_I_spec.html#x1-650004.2.4). */
    class Mode(
        val blockFlag: Boolean,
        val windowType: Int,
        val transformType: Int,
        val mapping: Int,
    )

    /**
     * The number of bits needed to represent [x]
     * (https://www.xiph.org/vorbis/doc/Vorbis_I_spec.html#x1-1190009.2.1).
     */
    fun iLog(x: Int): Int {
        var value = x
        var bits = 0
        while (value > 0) {
            bits++
            value = value ushr 1
        }
        return bits
    }

    /** Reads a Vorbis identification header from [headerData]. */
    fun readVorbisIdentificationHeader(headerData: ParsableByteArray): VorbisIdHeader {
        verifyVorbisHeaderCapturePattern(0x01, headerData, false)
        val version = headerData.readLittleEndianUnsignedIntToInt()
        val channels = headerData.readUnsignedByte()
        val sampleRate = headerData.readLittleEndianUnsignedIntToInt()
        var bitrateMaximum = headerData.readLittleEndianInt()
        if (bitrateMaximum <= 0) bitrateMaximum = Format.NO_VALUE
        var bitrateNominal = headerData.readLittleEndianInt()
        if (bitrateNominal <= 0) bitrateNominal = Format.NO_VALUE
        var bitrateMinimum = headerData.readLittleEndianInt()
        if (bitrateMinimum <= 0) bitrateMinimum = Format.NO_VALUE
        val blockSize = headerData.readUnsignedByte()
        val blockSize0 = 1 shl (blockSize and 0x0F)
        val blockSize1 = 1 shl ((blockSize and 0xF0) shr 4)
        val framingFlag = (headerData.readUnsignedByte() and 0x01) > 0
        // The raw Vorbis identification header is passed to the decoder as CSD buffer #1.
        val data = headerData.data.copyOf(headerData.limit())
        return VorbisIdHeader(
            version,
            channels,
            sampleRate,
            bitrateMaximum,
            bitrateNominal,
            bitrateMinimum,
            blockSize0,
            blockSize1,
            framingFlag,
            data,
        )
    }

    /**
     * Reads a Vorbis comment header (https://www.xiph.org/vorbis/doc/Vorbis_I_spec.html#x1-640004.3).
     * [hasMetadataHeader]: whether it starts with the packet type and 'vorbis' (Opus comment headers
     * do not); [hasFramingBit]: whether it ends with a framing bit.
     */
    fun readVorbisCommentHeader(
        headerData: ParsableByteArray,
        hasMetadataHeader: Boolean = true,
        hasFramingBit: Boolean = true,
    ): CommentHeader {
        if (hasMetadataHeader) verifyVorbisHeaderCapturePattern(0x03, headerData, quiet = false)
        var length = 7
        var len = headerData.readLittleEndianUnsignedInt().toInt()
        length += 4
        val vendor = headerData.readString(len)
        length += vendor.length
        val commentListLen = headerData.readLittleEndianUnsignedInt()
        length += 4
        val comments =
            Array(commentListLen.toInt()) {
                len = headerData.readLittleEndianUnsignedInt().toInt()
                length += 4
                val comment = headerData.readString(len)
                length += comment.length
                comment
            }
        if (hasFramingBit && (headerData.readUnsignedByte() and 0x01) == 0) {
            throw ParserException.createForMalformedContainer("framing bit expected to be set")
        }
        length += 1
        return CommentHeader(vendor, comments, length)
    }

    /** Builds a [Metadata] of [VorbisComment]s from `KEY=value` strings; null when there are none. */
    fun parseVorbisComments(vorbisComments: List<String>): Metadata? {
        val metadataEntries = ArrayList<Any>()
        for (vorbisComment in vorbisComments) {
            val keyAndValue = vorbisComment.split("=", limit = 2)
            if (keyAndValue.size != 2) {
                logger.w { "Failed to parse Vorbis comment: $vorbisComment" }
                continue
            }
            // METADATA_BLOCK_PICTURE (base64 cover art) stays an undecoded comment: Media3 decodes
            // it into a PictureFrame, which no player here reads.
            metadataEntries += VorbisComment(keyAndValue[0], keyAndValue[1])
        }
        return if (metadataEntries.isEmpty()) null else Metadata(metadataEntries)
    }

    /**
     * Verifies that [header] starts with [headerType] and 'vorbis'. When [quiet], returns false
     * rather than throwing on a mismatch.
     */
    fun verifyVorbisHeaderCapturePattern(
        headerType: Int,
        header: ParsableByteArray,
        quiet: Boolean,
    ): Boolean {
        val failure =
            when {
                header.bytesLeft() < 7 -> "too short header: ${header.bytesLeft()}"
                header.readUnsignedByte() != headerType -> "expected header type ${headerType.toString(16)}"
                // Stops reading at the first mismatching byte, as Media3's && chain does.
                !VORBIS.all { header.readUnsignedByte() == it.code } -> "expected characters 'vorbis'"
                else -> return true
            }
        if (quiet) return false
        throw ParserException.createForMalformedContainer(failure)
    }

    private const val VORBIS = "vorbis"

    /**
     * Reads the modes of a Vorbis setup header, skipping everything before them
     * (https://www.xiph.org/vorbis/doc/Vorbis_I_spec.html#x1-650004.2.4).
     */
    fun readVorbisModes(
        headerData: ParsableByteArray,
        channels: Int,
    ): Array<Mode> {
        verifyVorbisHeaderCapturePattern(0x05, headerData, false)
        val numberOfBooks = headerData.readUnsignedByte() + 1
        val bitArray = VorbisBitArray(headerData.data)
        bitArray.skipBits(headerData.getPosition() * 8)
        repeat(numberOfBooks) { skipBook(bitArray) }
        val timeCount = bitArray.readBits(6) + 1
        repeat(timeCount) {
            if (bitArray.readBits(16) != 0x00) {
                throw ParserException.createForMalformedContainer(
                    "placeholder of time domain transforms not zeroed out",
                )
            }
        }
        readFloors(bitArray)
        readResidues(bitArray)
        readMappings(channels, bitArray)
        val modes = readModes(bitArray)
        if (!bitArray.readBit()) {
            throw ParserException.createForMalformedContainer("framing bit after modes not set as expected")
        }
        return modes
    }

    private fun readModes(bitArray: VorbisBitArray): Array<Mode> {
        val modeCount = bitArray.readBits(6) + 1
        return Array(modeCount) {
            val blockFlag = bitArray.readBit()
            val windowType = bitArray.readBits(16)
            val transformType = bitArray.readBits(16)
            val mapping = bitArray.readBits(8)
            Mode(blockFlag, windowType, transformType, mapping)
        }
    }

    private fun readMappings(
        channels: Int,
        bitArray: VorbisBitArray,
    ) {
        val mappingsCount = bitArray.readBits(6) + 1
        for (i in 0 until mappingsCount) {
            val mappingType = bitArray.readBits(16)
            if (mappingType != 0) {
                logger.e { "mapping type other than 0 not supported: $mappingType" }
                continue
            }
            val submaps = if (bitArray.readBit()) bitArray.readBits(4) + 1 else 1
            if (bitArray.readBit()) {
                val couplingSteps = bitArray.readBits(8) + 1
                repeat(couplingSteps) {
                    bitArray.skipBits(iLog(channels - 1)) // magnitude
                    bitArray.skipBits(iLog(channels - 1)) // angle
                }
            }
            if (bitArray.readBits(2) != 0x00) {
                throw ParserException.createForMalformedContainer(
                    "to reserved bits must be zero after mapping coupling steps",
                )
            }
            if (submaps > 1) {
                repeat(channels) { bitArray.skipBits(4) } // mappingMux
            }
            repeat(submaps) {
                bitArray.skipBits(8) // discard
                bitArray.skipBits(8) // submapFloor
                bitArray.skipBits(8) // submapResidue
            }
        }
    }

    private fun readResidues(bitArray: VorbisBitArray) {
        val residueCount = bitArray.readBits(6) + 1
        repeat(residueCount) {
            val residueType = bitArray.readBits(16)
            if (residueType > 2) {
                throw ParserException.createForMalformedContainer("residueType greater than 2 is not decodable")
            }
            bitArray.skipBits(24) // begin
            bitArray.skipBits(24) // end
            bitArray.skipBits(24) // partitionSize (add one)
            val classifications = bitArray.readBits(6) + 1
            bitArray.skipBits(8) // classbook
            val cascade = IntArray(classifications)
            for (j in 0 until classifications) {
                var highBits = 0
                val lowBits = bitArray.readBits(3)
                if (bitArray.readBit()) highBits = bitArray.readBits(5)
                cascade[j] = highBits * 8 + lowBits
            }
            for (j in 0 until classifications) {
                for (k in 0 until 8) {
                    if (cascade[j] and (0x01 shl k) != 0) bitArray.skipBits(8) // discard
                }
            }
        }
    }

    private fun readFloors(bitArray: VorbisBitArray) {
        val floorCount = bitArray.readBits(6) + 1
        repeat(floorCount) {
            when (val floorType = bitArray.readBits(16)) {
                0 -> {
                    bitArray.skipBits(8) // order
                    bitArray.skipBits(16) // rate
                    bitArray.skipBits(16) // barkMapSize
                    bitArray.skipBits(6) // amplitudeBits
                    bitArray.skipBits(8) // amplitudeOffset
                    val floorNumberOfBooks = bitArray.readBits(4) + 1
                    repeat(floorNumberOfBooks) { bitArray.skipBits(8) }
                }
                1 -> {
                    val partitions = bitArray.readBits(5)
                    var maximumClass = -1
                    val partitionClassList = IntArray(partitions)
                    for (j in 0 until partitions) {
                        partitionClassList[j] = bitArray.readBits(4)
                        if (partitionClassList[j] > maximumClass) maximumClass = partitionClassList[j]
                    }
                    val classDimensions = IntArray(maximumClass + 1)
                    for (j in classDimensions.indices) {
                        classDimensions[j] = bitArray.readBits(3) + 1
                        val classSubclasses = bitArray.readBits(2)
                        if (classSubclasses > 0) bitArray.skipBits(8) // classMasterbooks
                        repeat(1 shl classSubclasses) { bitArray.skipBits(8) } // subclassBook (subtract 1)
                    }
                    bitArray.skipBits(2) // multiplier (add one)
                    val rangeBits = bitArray.readBits(4)
                    var count = 0
                    var k = 0
                    for (j in 0 until partitions) {
                        val idx = partitionClassList[j]
                        count += classDimensions[idx]
                        while (k < count) {
                            bitArray.skipBits(rangeBits) // floorValue
                            k++
                        }
                    }
                }
                else -> throw ParserException.createForMalformedContainer(
                    "floor type greater than 1 not decodable: $floorType",
                )
            }
        }
    }

    private fun skipBook(bitArray: VorbisBitArray) {
        if (bitArray.readBits(24) != 0x564342) {
            throw ParserException.createForMalformedContainer(
                "expected code book to start with [0x56, 0x43, 0x42] at ${bitArray.getPosition()}",
            )
        }
        val dimensions = bitArray.readBits(16)
        val entries = bitArray.readBits(24)
        val isOrdered = bitArray.readBit()
        if (!isOrdered) {
            val isSparse = bitArray.readBit()
            repeat(entries) {
                if (isSparse) {
                    if (bitArray.readBit()) bitArray.skipBits(5) // lengthMap entry
                } else {
                    bitArray.skipBits(5) // lengthMap entry
                }
            }
        } else {
            bitArray.skipBits(5) // length
            var i = 0
            while (i < entries) {
                i += bitArray.readBits(iLog(entries - i)) // num
            }
        }
        val lookupType = bitArray.readBits(4)
        if (lookupType > 2) {
            throw ParserException.createForMalformedContainer("lookup type greater than 2 not decodable: $lookupType")
        } else if (lookupType == 1 || lookupType == 2) {
            bitArray.skipBits(32) // minimumValue
            bitArray.skipBits(32) // deltaValue
            val valueBits = bitArray.readBits(4) + 1
            bitArray.skipBits(1) // sequenceP
            val lookupValuesCount: Long =
                if (lookupType == 1) {
                    if (dimensions != 0) mapType1QuantValues(entries.toLong(), dimensions.toLong()) else 0
                } else {
                    entries.toLong() * dimensions
                }
            // Discard (no decoding required yet).
            bitArray.skipBits((lookupValuesCount * valueBits).toInt())
        }
    }

    private fun mapType1QuantValues(
        entries: Long,
        dimension: Long,
    ): Long = floor(entries.toDouble().pow(1.0 / dimension)).toLong()
}
