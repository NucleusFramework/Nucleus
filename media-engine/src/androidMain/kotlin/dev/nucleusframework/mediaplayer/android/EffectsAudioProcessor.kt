package dev.nucleusframework.mediaplayer.android

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import dev.nucleusframework.mediaplayer.EqualizerBand
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The same processing as the desktop's audio effect (`audio_effect.h`) and the web's graph, in
 * ExoPlayer's audio chain: peaking filters at the frequencies asked for, a gain, and the RMS level
 * of the result. 16-bit or float PCM, interleaved; the platform's `Equalizer` would impose the
 * device's bands, and its effects run past any measurement the app can make.
 */
@UnstableApi
internal class EffectsAudioProcessor : BaseAudioProcessor() {
    // Set from any thread, applied on the playback thread at its next buffer.
    @Volatile private var gain = 1.0

    @Volatile private var bands: List<EqualizerBand> = emptyList()

    @Volatile private var version = 0

    /** The RMS level of the last buffer, in dBFS; null before any. */
    @Volatile var levelDb: Float? = null
        private set

    private var applied = -1
    private var filters: List<Biquad> = emptyList()

    fun set(
        gainDb: Float,
        bands: List<EqualizerBand>,
    ) {
        gain = 10.0.pow(gainDb / DB_PER_DECADE_AMPLITUDE)
        this.bands = bands
        version++
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        applied = -1
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val format = inputAudioFormat
        val channels = format.channelCount
        if (applied != version) {
            applied = version
            filters = bands.mapNotNull { Biquad.peaking(it, format.sampleRate, channels) }
        }
        val size = inputBuffer.remaining()
        val out = replaceOutputBuffer(size).order(ByteOrder.nativeOrder())
        val input = inputBuffer.order(ByteOrder.nativeOrder())
        val float = format.encoding == C.ENCODING_PCM_FLOAT
        val count = if (float) size / FLOAT_BYTES else size / SHORT_BYTES
        var sum = 0.0
        for (i in 0 until count) {
            var x = if (float) input.float.toDouble() else input.short / SHORT_SCALE
            val c = i % channels
            for (f in filters) x = f.process(x, c)
            x *= gain
            sum += x * x
            if (float) {
                out.putFloat(x.toFloat())
            } else {
                out.putShort(
                    (x * SHORT_SCALE)
                        .coerceIn(
                            Short.MIN_VALUE.toDouble(),
                            Short.MAX_VALUE.toDouble(),
                        ).toInt()
                        .toShort(),
                )
            }
        }
        out.flip()
        if (count > 0) {
            val rms = sqrt(sum / count)
            levelDb =
                if (rms >
                    0
                ) {
                    maxOf(SILENCE_DB, (DB_PER_DECADE_AMPLITUDE * log10(rms))).toFloat()
                } else {
                    SILENCE_DB.toFloat()
                }
        }
    }

    override fun onFlush() {
        filters.forEach(Biquad::reset)
    }

    /** An RBJ peaking filter, transposed direct form II, one state per channel. */
    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
        channels: Int,
    ) {
        private val z1 = DoubleArray(channels)
        private val z2 = DoubleArray(channels)

        fun process(
            x: Double,
            c: Int,
        ): Double {
            val y = b0 * x + z1[c]
            z1[c] = b1 * x - a1 * y + z2[c]
            z2[c] = b2 * x - a2 * y
            return y
        }

        fun reset() {
            z1.fill(0.0)
            z2.fill(0.0)
        }

        companion object {
            private const val Q = 1.41 // about an octave

            @Suppress("MagicNumber") // the RBJ cookbook's coefficients
            fun peaking(
                band: EqualizerBand,
                rate: Int,
                channels: Int,
            ): Biquad? {
                if (band.gainDb == 0f || band.frequencyHz <= 0f || band.frequencyHz >= rate / 2f) return null
                val a = 10.0.pow(band.gainDb / (2 * DB_PER_DECADE_AMPLITUDE))
                val w0 = 2 * Math.PI * band.frequencyHz / rate
                val alpha = sin(w0) / (2 * Q)
                val a0 = 1 + alpha / a
                return Biquad(
                    (1 + alpha * a) / a0,
                    -2 * cos(w0) / a0,
                    (1 - alpha * a) / a0,
                    -2 * cos(w0) / a0,
                    (1 - alpha / a) / a0,
                    channels,
                )
            }
        }
    }

    private companion object {
        const val DB_PER_DECADE_AMPLITUDE = 20.0
        const val SHORT_SCALE = 32768.0
        const val FLOAT_BYTES = 4
        const val SHORT_BYTES = 2
        const val SILENCE_DB = -100.0
    }
}

/** ExoPlayer's renderers with [effects] in their audio sink's chain. */
@UnstableApi
internal class EffectsRenderersFactory(
    context: Context,
    private val effects: EffectsAudioProcessor,
) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink =
        DefaultAudioSink
            .Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioProcessors(arrayOf(effects))
            .build()
}
