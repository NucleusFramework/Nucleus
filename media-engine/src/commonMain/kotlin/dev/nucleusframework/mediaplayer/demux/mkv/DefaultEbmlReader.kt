// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.mkv.DefaultEbmlReader), Apache License 2.0.
// Nothing was left out.
package dev.nucleusframework.mediaplayer.demux.mkv

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.ParserException

/** Default implementation of [EbmlReader]. */
@Suppress("MagicNumber", "ReturnCount", "ThrowsCount")
internal class DefaultEbmlReader : EbmlReader {
    private val scratch = ByteArray(8)
    private val masterElementsStack = ArrayDeque<MasterElement>()
    private val varintReader = VarintReader()
    private var processor: EbmlProcessor? = null
    private var elementState = ELEMENT_STATE_READ_ID
    private var elementId = 0
    private var elementContentSize = 0L

    override fun init(processor: EbmlProcessor) {
        this.processor = processor
    }

    override fun reset() {
        elementState = ELEMENT_STATE_READ_ID
        masterElementsStack.clear()
        varintReader.reset()
    }

    override fun read(input: ExtractorInput): Boolean {
        val processor = checkNotNull(processor)
        while (true) {
            val head = masterElementsStack.firstOrNull()
            if (head != null && input.position >= head.elementEndPosition) {
                processor.endMasterElement(masterElementsStack.removeFirst().elementId)
                return true
            }

            if (elementState == ELEMENT_STATE_READ_ID) {
                var result = varintReader.readUnsignedVarint(input, true, false, MAX_ID_BYTES)
                if (result == C.RESULT_MAX_LENGTH_EXCEEDED.toLong()) {
                    result = maybeResyncToNextLevel1Element(input, processor)
                }
                if (result == C.RESULT_END_OF_INPUT.toLong()) {
                    return false
                }
                // Element IDs are at most 4 bytes, so we can cast to integers.
                elementId = result.toInt()
                elementState = ELEMENT_STATE_READ_CONTENT_SIZE
            }

            if (elementState == ELEMENT_STATE_READ_CONTENT_SIZE) {
                elementContentSize = varintReader.readUnsignedVarint(input, false, true, MAX_LENGTH_BYTES)
                elementState = ELEMENT_STATE_READ_CONTENT
            }

            when (val type = processor.getElementType(elementId)) {
                EbmlProcessor.ELEMENT_TYPE_MASTER -> {
                    val elementContentPosition = input.position
                    val elementEndPosition = elementContentPosition + elementContentSize
                    masterElementsStack.addFirst(MasterElement(elementId, elementEndPosition))
                    processor.startMasterElement(elementId, elementContentPosition, elementContentSize)
                    elementState = ELEMENT_STATE_READ_ID
                    return true
                }
                EbmlProcessor.ELEMENT_TYPE_UNSIGNED_INT -> {
                    if (elementContentSize > MAX_INTEGER_ELEMENT_SIZE_BYTES) {
                        throw ParserException.createForMalformedContainer("Invalid integer size: $elementContentSize")
                    }
                    processor.integerElement(elementId, readInteger(input, elementContentSize.toInt()))
                    elementState = ELEMENT_STATE_READ_ID
                    return true
                }
                EbmlProcessor.ELEMENT_TYPE_FLOAT -> {
                    if (elementContentSize != VALID_FLOAT32_ELEMENT_SIZE_BYTES.toLong() &&
                        elementContentSize != VALID_FLOAT64_ELEMENT_SIZE_BYTES.toLong()
                    ) {
                        throw ParserException.createForMalformedContainer("Invalid float size: $elementContentSize")
                    }
                    processor.floatElement(elementId, readFloat(input, elementContentSize.toInt()))
                    elementState = ELEMENT_STATE_READ_ID
                    return true
                }
                EbmlProcessor.ELEMENT_TYPE_STRING -> {
                    if (elementContentSize > Int.MAX_VALUE) {
                        throw ParserException.createForMalformedContainer("String element size: $elementContentSize")
                    }
                    processor.stringElement(elementId, readString(input, elementContentSize.toInt()))
                    elementState = ELEMENT_STATE_READ_ID
                    return true
                }
                EbmlProcessor.ELEMENT_TYPE_BINARY -> {
                    processor.binaryElement(elementId, elementContentSize.toInt(), input)
                    elementState = ELEMENT_STATE_READ_ID
                    return true
                }
                EbmlProcessor.ELEMENT_TYPE_UNKNOWN -> {
                    input.skipFully(elementContentSize.toInt())
                    elementState = ELEMENT_STATE_READ_ID
                }
                else -> throw ParserException.createForMalformedContainer("Invalid element type $type")
            }
        }
    }

    /**
     * Does a byte by byte search to try and find the next level 1 element. This method is called
     * if some invalid data is encountered in the parser.
     *
     * Returns the ID of the next level 1 element found, the input being positioned after it.
     */
    private fun maybeResyncToNextLevel1Element(
        input: ExtractorInput,
        processor: EbmlProcessor,
    ): Long {
        input.resetPeekPosition()
        while (true) {
            input.peekFully(scratch, 0, MAX_ID_BYTES)
            val varintLength = VarintReader.parseUnsignedVarintLength(scratch[0].toInt())
            if (varintLength != C.LENGTH_UNSET.toInt() && varintLength <= MAX_ID_BYTES) {
                val potentialId = VarintReader.assembleVarint(scratch, varintLength, false).toInt()
                if (processor.isLevel1Element(potentialId)) {
                    input.skipFully(varintLength)
                    return potentialId.toLong()
                }
            }
            input.skipFully(1)
        }
    }

    /** Reads and returns an integer of length [byteLength] from [input]. */
    private fun readInteger(
        input: ExtractorInput,
        byteLength: Int,
    ): Long {
        input.readFully(scratch, 0, byteLength)
        var value = 0L
        for (i in 0 until byteLength) {
            value = (value shl 8) or (scratch[i].toLong() and 0xFF)
        }
        return value
    }

    /** Reads and returns a float of length [byteLength] from [input]. */
    private fun readFloat(
        input: ExtractorInput,
        byteLength: Int,
    ): Double {
        val integerValue = readInteger(input, byteLength)
        return if (byteLength == VALID_FLOAT32_ELEMENT_SIZE_BYTES) {
            Float.fromBits(integerValue.toInt()).toDouble()
        } else {
            Double.fromBits(integerValue)
        }
    }

    /** Reads a string of length [byteLength] from [input], zero padding removed. */
    private fun readString(
        input: ExtractorInput,
        byteLength: Int,
    ): String {
        if (byteLength == 0) return ""
        val stringBytes = ByteArray(byteLength)
        input.readFully(stringBytes, 0, byteLength)
        // Remove zero padding.
        var trimmedLength = byteLength
        while (trimmedLength > 0 && stringBytes[trimmedLength - 1].toInt() == 0) {
            trimmedLength--
        }
        return stringBytes.decodeToString(0, trimmedLength)
    }

    /** Used in [masterElementsStack] to track when the current master element ends. */
    private class MasterElement(
        val elementId: Int,
        val elementEndPosition: Long,
    )

    private companion object {
        const val ELEMENT_STATE_READ_ID = 0
        const val ELEMENT_STATE_READ_CONTENT_SIZE = 1
        const val ELEMENT_STATE_READ_CONTENT = 2

        const val MAX_ID_BYTES = 4
        const val MAX_LENGTH_BYTES = 8

        const val MAX_INTEGER_ELEMENT_SIZE_BYTES = 8
        const val VALID_FLOAT32_ELEMENT_SIZE_BYTES = 4
        const val VALID_FLOAT64_ELEMENT_SIZE_BYTES = 8
    }
}
