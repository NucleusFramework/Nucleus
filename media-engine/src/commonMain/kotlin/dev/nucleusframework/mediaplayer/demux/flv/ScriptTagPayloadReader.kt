// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.flv.ScriptTagPayloadReader),
// Apache License 2.0. Left out: AMF dates are read and dropped (no java.util.Date in common code).
// Added: onMetaData's framerate, width and height, which Media3 does not read.
package dev.nucleusframework.mediaplayer.demux.flv

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.DiscardingTrackOutput
import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray

/** Parses Script Data tags from an FLV stream and extracts metadata information. */
internal class ScriptTagPayloadReader : TagPayloadReader(DiscardingTrackOutput()) {
    /** The duration of `onMetaData`, or [C.TIME_UNSET]. */
    var durationUs: Long = C.TIME_UNSET
        private set

    var keyFrameTimesUs: LongArray = LongArray(0)
        private set

    var keyFrameTagPositions: LongArray = LongArray(0)
        private set

    /** The `framerate` of `onMetaData`, or [Format.NO_VALUE]. */
    var frameRate: Float = Format.NO_VALUE.toFloat()
        private set

    /** The `width` of `onMetaData`, or [Format.NO_VALUE]. */
    var width: Int = Format.NO_VALUE
        private set

    /** The `height` of `onMetaData`, or [Format.NO_VALUE]. */
    var height: Int = Format.NO_VALUE
        private set

    override fun seek() = Unit

    override fun parseHeader(data: ParsableByteArray): Boolean = true

    override fun parsePayload(
        data: ParsableByteArray,
        timeUs: Long,
    ): Boolean {
        val nameType = readAmfType(data)
        if (nameType != AMF_TYPE_STRING) {
            // Ignore segments with unexpected name type.
            return false
        }
        val name = readAmfString(data)
        if (name != NAME_METADATA) {
            // Only the metadata is of interest.
            return false
        }
        if (data.bytesLeft() == 0) {
            // The metadata script tag has no value.
            return false
        }
        val type = readAmfType(data)
        if (type != AMF_TYPE_ECMA_ARRAY) {
            // This metadata is of no interest.
            return false
        }
        val metadata = readAmfEcmaArray(data)
        // Set the duration to the value contained in the metadata, if present.
        val durationSeconds = metadata[KEY_DURATION]
        if (durationSeconds is Double && durationSeconds > 0.0) {
            durationUs = (durationSeconds * C.MICROS_PER_SECOND).toLong()
        }
        readVideoInfo(metadata)
        // Set the key frame times and positions to the value contained in the metadata, if present.
        val keyFrames = metadata[KEY_KEY_FRAMES]
        if (keyFrames is Map<*, *>) {
            val positions = keyFrames[KEY_FILE_POSITIONS]
            val timesSeconds = keyFrames[KEY_TIMES]
            if (positions is List<*> && timesSeconds is List<*>) {
                val keyFrameCount = timesSeconds.size
                keyFrameTimesUs = LongArray(keyFrameCount)
                keyFrameTagPositions = LongArray(keyFrameCount)
                for (i in 0 until keyFrameCount) {
                    val position = positions.getOrNull(i)
                    val timeSeconds = timesSeconds[i]
                    if (timeSeconds is Double && position is Double) {
                        keyFrameTimesUs[i] = (timeSeconds * C.MICROS_PER_SECOND).toLong()
                        keyFrameTagPositions[i] = position.toLong()
                    } else {
                        keyFrameTimesUs = LongArray(0)
                        keyFrameTagPositions = LongArray(0)
                        break
                    }
                }
            }
        }
        return false
    }

    /** Not in Media3: the video values our player needs before the first frame. */
    private fun readVideoInfo(metadata: Map<String, Any>) {
        val frameRate = metadata[KEY_FRAME_RATE]
        if (frameRate is Double && frameRate > 0.0) this.frameRate = frameRate.toFloat()
        val width = metadata[KEY_WIDTH]
        if (width is Double && width > 0.0) this.width = width.toInt()
        val height = metadata[KEY_HEIGHT]
        if (height is Double && height > 0.0) this.height = height.toInt()
    }

    private companion object {
        const val NAME_METADATA = "onMetaData"
        const val KEY_DURATION = "duration"
        const val KEY_KEY_FRAMES = "keyframes"
        const val KEY_FILE_POSITIONS = "filepositions"
        const val KEY_TIMES = "times"
        const val KEY_FRAME_RATE = "framerate"
        const val KEY_WIDTH = "width"
        const val KEY_HEIGHT = "height"

        // AMF object types.
        const val AMF_TYPE_NUMBER = 0
        const val AMF_TYPE_BOOLEAN = 1
        const val AMF_TYPE_STRING = 2
        const val AMF_TYPE_OBJECT = 3
        const val AMF_TYPE_ECMA_ARRAY = 8
        const val AMF_TYPE_END_MARKER = 9
        const val AMF_TYPE_STRICT_ARRAY = 10
        const val AMF_TYPE_DATE = 11

        fun readAmfType(data: ParsableByteArray): Int = data.readUnsignedByte()

        fun readAmfBoolean(data: ParsableByteArray): Boolean = data.readUnsignedByte() == 1

        fun readAmfDouble(data: ParsableByteArray): Double = Double.fromBits(data.readLong())

        fun readAmfString(data: ParsableByteArray): String {
            val size = data.readUnsignedShort()
            val position = data.getPosition()
            data.skipBytes(size)
            return data.data.decodeToString(position, position + size)
        }

        fun readAmfStrictArray(data: ParsableByteArray): List<Any> {
            val count = data.readUnsignedIntToInt()
            val list = ArrayList<Any>(count)
            repeat(count) {
                val type = readAmfType(data)
                readAmfData(data, type)?.let { list += it }
            }
            return list
        }

        fun readAmfObject(data: ParsableByteArray): Map<String, Any> {
            val map = HashMap<String, Any>()
            while (true) {
                val key = readAmfString(data)
                val type = readAmfType(data)
                if (type == AMF_TYPE_END_MARKER) break
                readAmfData(data, type)?.let { map[key] = it }
            }
            return map
        }

        fun readAmfEcmaArray(data: ParsableByteArray): Map<String, Any> {
            val count = data.readUnsignedIntToInt()
            val map = HashMap<String, Any>(count)
            repeat(count) {
                val key = readAmfString(data)
                val type = readAmfType(data)
                readAmfData(data, type)?.let { map[key] = it }
            }
            return map
        }

        /** Reads an AMF date and drops it: nothing reads dates (Media3 builds a `java.util.Date`). */
        fun readAmfDate(data: ParsableByteArray): Any? {
            readAmfDouble(data)
            data.skipBytes(2) // Skip reserved bytes.
            return null
        }

        fun readAmfData(
            data: ParsableByteArray,
            type: Int,
        ): Any? =
            when (type) {
                AMF_TYPE_NUMBER -> readAmfDouble(data)
                AMF_TYPE_BOOLEAN -> readAmfBoolean(data)
                AMF_TYPE_STRING -> readAmfString(data)
                AMF_TYPE_OBJECT -> readAmfObject(data)
                AMF_TYPE_ECMA_ARRAY -> readAmfEcmaArray(data)
                AMF_TYPE_STRICT_ARRAY -> readAmfStrictArray(data)
                AMF_TYPE_DATE -> readAmfDate(data)
                // No warning: there are types knowingly not supported.
                else -> null
            }
    }
}
