// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.AacUtil), Apache License 2.0.
// Left out: everything but parseAudioSpecificConfig without forceReadToEnd (GASpecificConfig
// parsing, AudioSpecificConfig builders, sample count and bitrate constants).
package dev.nucleusframework.mediaplayer.demux.flv

import dev.nucleusframework.mediaplayer.demux.ParsableBitArray
import dev.nucleusframework.mediaplayer.demux.ParserException

/** Utility methods for handling AAC audio streams. */
@Suppress("MagicNumber")
internal object AacUtil {
    /** Holds sample format information from an AudioSpecificConfig. */
    class Config(
        val sampleRateHz: Int,
        val channelCount: Int,
        val codecs: String,
    )

    private const val AUDIO_SPECIFIC_CONFIG_FREQUENCY_INDEX_ARBITRARY = 0xF
    private val AUDIO_SPECIFIC_CONFIG_SAMPLING_RATE_TABLE =
        intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    private const val AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID = -1
    private val AUDIO_SPECIFIC_CONFIG_CHANNEL_COUNT_TABLE =
        intArrayOf(
            0,
            1, // mono: <FC>
            2, // stereo: (FL, FR)
            3, // 3.0: <FC>, (FL, FR)
            4, // 4.0: <FC>, (FL, FR), <BC>
            5, // 5.0 back: <FC>, (FL, FR), (SL, SR)
            6, // 5.1 back: <FC>, (FL, FR), (SL, SR), <BC>, [LFE]
            8, // 7.1 wide back: <FC>, (FCL, FCR), (FL, FR), (SL, SR), [LFE]
            AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID,
            AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID,
            AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID,
            7, // 6.1: <FC>, (FL, FR), (SL, SR), <RC>, [LFE]
            8, // 7.1: <FC>, (FL, FR), (SL, SR), (BL, BR), [LFE]
            AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID,
            8, // 7.1 top: <FC>, (FL, FR), (SL, SR), [LFE], (FTL, FTR)
            AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID,
        )

    private const val CODECS_STRING_PREFIX = "mp4a.40."

    // Spectral Band Replication.
    private const val AUDIO_OBJECT_TYPE_AAC_SBR = 5

    // Error Resilient Bit-Sliced Arithmetic Coding.
    private const val AUDIO_OBJECT_TYPE_AAC_ER_BSAC = 22

    // Parametric Stereo.
    private const val AUDIO_OBJECT_TYPE_AAC_PS = 29

    // Escape code for extended audio object types.
    private const val AUDIO_OBJECT_TYPE_ESCAPE = 31

    /** Parses an AAC AudioSpecificConfig, as defined in ISO 14496-3 1.6.2.1. */
    fun parseAudioSpecificConfig(audioSpecificConfig: ByteArray): Config {
        val bitArray = ParsableBitArray(audioSpecificConfig)
        var audioObjectType = getAudioObjectType(bitArray)
        var sampleRateHz = getSamplingFrequency(bitArray)
        var channelConfiguration = bitArray.readBits(4)
        val codecs = CODECS_STRING_PREFIX + audioObjectType
        if (audioObjectType == AUDIO_OBJECT_TYPE_AAC_SBR || audioObjectType == AUDIO_OBJECT_TYPE_AAC_PS) {
            // For an AAC bitstream using spectral band replication (SBR) or parametric stereo (PS)
            // with explicit signaling, return the extension sampling frequency as the sample rate
            // of the content; this is identical to the sample rate of the decoded output but may
            // differ from the sample rate set above.
            sampleRateHz = getSamplingFrequency(bitArray)
            audioObjectType = getAudioObjectType(bitArray)
            if (audioObjectType == AUDIO_OBJECT_TYPE_AAC_ER_BSAC) {
                // Use the extensionChannelConfiguration.
                channelConfiguration = bitArray.readBits(4)
            }
        }
        // For supported containers, bits_to_decode() is always 0.
        val channelCount = AUDIO_SPECIFIC_CONFIG_CHANNEL_COUNT_TABLE[channelConfiguration]
        if (channelCount == AUDIO_SPECIFIC_CONFIG_CHANNEL_CONFIGURATION_INVALID) {
            throw ParserException.createForMalformedContainer(null, null)
        }
        return Config(sampleRateHz, channelCount, codecs)
    }

    private fun getAudioObjectType(bitArray: ParsableBitArray): Int {
        var audioObjectType = bitArray.readBits(5)
        if (audioObjectType == AUDIO_OBJECT_TYPE_ESCAPE) {
            audioObjectType = 32 + bitArray.readBits(6)
        }
        return audioObjectType
    }

    private fun getSamplingFrequency(bitArray: ParsableBitArray): Int {
        val frequencyIndex = bitArray.readBits(4)
        return when {
            frequencyIndex == AUDIO_SPECIFIC_CONFIG_FREQUENCY_INDEX_ARBITRARY -> {
                if (bitArray.bitsLeft() < 24) {
                    throw ParserException.createForMalformedContainer("AAC header insufficient data", null)
                }
                bitArray.readBits(24)
            }
            frequencyIndex < 13 -> AUDIO_SPECIFIC_CONFIG_SAMPLING_RATE_TABLE[frequencyIndex]
            else -> throw ParserException.createForMalformedContainer("AAC header wrong Sampling Frequency Index", null)
        }
    }
}
