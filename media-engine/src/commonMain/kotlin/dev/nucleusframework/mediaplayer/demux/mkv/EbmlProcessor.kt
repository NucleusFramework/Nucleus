// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.mkv.EbmlProcessor), Apache License 2.0.
// Nothing was left out (the @IntDef annotation became plain Int constants).
package dev.nucleusframework.mediaplayer.demux.mkv

import dev.nucleusframework.mediaplayer.demux.ExtractorInput

/** Defines EBML element IDs/types and processes events. */
internal interface EbmlProcessor {
    /** The type of the element with [id]: one of the `ELEMENT_TYPE_*` constants. */
    fun getElementType(id: Int): Int

    /** Whether [id] is the ID of a level 1 element. */
    fun isLevel1Element(id: Int): Boolean

    /** Called when the start of a master element is encountered. */
    fun startMasterElement(
        id: Int,
        contentPosition: Long,
        contentSize: Long,
    )

    /** Called when the end of a master element is encountered. */
    fun endMasterElement(id: Int)

    /** Called when an integer element is encountered. */
    fun integerElement(
        id: Int,
        value: Long,
    )

    /** Called when a float element is encountered. */
    fun floatElement(
        id: Int,
        value: Double,
    )

    /** Called when a string element is encountered. */
    fun stringElement(
        id: Int,
        value: String,
    )

    /**
     * Called when a binary element is encountered. The implementation must read exactly
     * [contentsSize] bytes from [input] before returning.
     */
    fun binaryElement(
        id: Int,
        contentsSize: Int,
        input: ExtractorInput,
    )

    companion object {
        /** Type for unknown elements. */
        const val ELEMENT_TYPE_UNKNOWN = 0

        /** Type for elements that contain child elements. */
        const val ELEMENT_TYPE_MASTER = 1

        /** Type for integer value elements of up to 8 bytes. */
        const val ELEMENT_TYPE_UNSIGNED_INT = 2

        /** Type for string elements. */
        const val ELEMENT_TYPE_STRING = 3

        /** Type for binary elements. */
        const val ELEMENT_TYPE_BINARY = 4

        /** Type for IEEE floating point value elements of either 4 or 8 bytes. */
        const val ELEMENT_TYPE_FLOAT = 5
    }
}
