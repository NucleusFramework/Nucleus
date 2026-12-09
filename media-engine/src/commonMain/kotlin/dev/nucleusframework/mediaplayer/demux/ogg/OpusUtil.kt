// Ported from AndroidX Media3 1.10.1 (androidx.media3.container.OpusUtil), Apache License 2.0.
// Left out: the ByteBuffer sample counters and needToDecodeOpusFrame (unused by Ogg).
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.C

/** Utility methods for handling Opus audio streams. */
@Suppress("MagicNumber")
internal object OpusUtil {
    /** Opus streams are always 48000 Hz. */
    const val SAMPLE_RATE = 48_000

    /** Maximum achievable Opus bitrate (RFC 6716, section 2.1.1). */
    const val MAX_BYTES_PER_SECOND = 510 * 1000 / 8

    private const val DEFAULT_SEEK_PRE_ROLL_SAMPLES = 3840L

    /** The channel count of an Opus Identification Header (RFC 7845). */
    fun getChannelCount(header: ByteArray): Int = header[9].toInt() and 0xFF

    /**
     * Codec initialization data from an Opus Identification Header, laid out as Media3 does: the
     * header, then the pre-skip and the seek pre-roll in nanoseconds, each 8 bytes in native order.
     */
    fun buildInitializationData(header: ByteArray): List<ByteArray> {
        val preSkipSamples = getPreSkipSamples(header)
        val preSkipNanos = sampleCountToNanoseconds(preSkipSamples.toLong())
        val seekPreRollNanos = sampleCountToNanoseconds(DEFAULT_SEEK_PRE_ROLL_SAMPLES)
        return listOf(header, buildNativeOrderByteArray(preSkipNanos), buildNativeOrderByteArray(seekPreRollNanos))
    }

    /** The duration of an audio packet, in microseconds (RFC 6716, sections 3.1 and 3.2). */
    fun getPacketDurationUs(buffer: ByteArray): Long =
        getPacketDurationUs(
            buffer[0],
            if (buffer.size >
                1
            ) {
                buffer[1]
            } else {
                0
            },
        )

    /** The number of pre-skip samples of an Opus Identification Header. */
    fun getPreSkipSamples(header: ByteArray): Int =
        ((header[11].toInt() and 0xFF) shl 8) or (header[10].toInt() and 0xFF)

    private fun getPacketDurationUs(
        packetByte0: Byte,
        packetByte1: Byte,
    ): Long {
        val toc = packetByte0.toInt() and 0xFF
        val frames =
            when (toc and 0x3) {
                0 -> 1
                1, 2 -> 2
                else -> packetByte1.toInt() and 0x3F
            }
        val config = toc shr 3
        val length = config and 0x3
        val frameDurationUs =
            when {
                config >= 16 -> 2500 shl length
                config >= 12 -> 10000 shl (length and 0x1)
                length == 3 -> 60000
                else -> 10000 shl length
            }
        return frames.toLong() * frameDurationUs
    }

    /**
     * [value] as 8 bytes in the platform's native order, as Media3's `ByteOrder.nativeOrder()`. Every
     * target this runs on (x86-64 and ARM64 JVMs, iOS, JS, wasm) is little-endian.
     */
    private fun buildNativeOrderByteArray(value: Long): ByteArray = ByteArray(8) { i -> (value ushr (8 * i)).toByte() }

    private fun sampleCountToNanoseconds(sampleCount: Long): Long = (sampleCount * C.NANOS_PER_SECOND) / SAMPLE_RATE
}
