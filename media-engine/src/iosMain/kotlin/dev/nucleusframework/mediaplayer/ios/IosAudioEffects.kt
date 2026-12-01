@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.mediaplayer.ios

import dev.nucleusframework.mediaplayer.EqualizerBand
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVAudioMix
import platform.AVFoundation.AVMutableAudioMix
import platform.AVFoundation.AVMutableAudioMixInputParameters
import platform.CoreAudioTypes.AudioBufferList
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatFlagIsFloat
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreMedia.CMItemCountVar
import platform.MediaToolbox.MTAudioProcessingTapCallbacks
import platform.MediaToolbox.MTAudioProcessingTapCreate
import platform.MediaToolbox.MTAudioProcessingTapFlagsVar
import platform.MediaToolbox.MTAudioProcessingTapGetSourceAudio
import platform.MediaToolbox.MTAudioProcessingTapGetStorage
import platform.MediaToolbox.MTAudioProcessingTapRef
import platform.MediaToolbox.MTAudioProcessingTapRefVar
import platform.MediaToolbox.kMTAudioProcessingTapCallbacksVersion_0
import platform.MediaToolbox.kMTAudioProcessingTapCreationFlag_PostEffects
import kotlin.concurrent.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The audio effects of an iOS session ([dev.nucleusframework.mediaplayer.MediaPlaybackState.loudnessGainDb]
 * and `equalizer`), the same processing as the desktop's: RBJ peaking filters (Q 1.41) then a
 * gain, and the RMS level of what comes out ([levelDb]). Run by an `MTAudioProcessingTap` on the
 * item's audio mix, on Core Audio's thread, which allocates nothing: the parameters asked for are
 * one immutable object swapped atomically. AVFoundation applies an audio mix to files only (not HLS).
 */
internal class IosAudioEffects {
    private class Params(
        val gainDb: Float,
        val hz: FloatArray,
        val db: FloatArray,
    )

    private val asked = AtomicReference(Params(0f, FloatArray(0), FloatArray(0)))

    /** The RMS level of the last buffer processed, in dBFS; NaN before any. */
    @Volatile
    var levelDb: Float = Float.NaN
        private set

    // Core Audio's thread only.
    private var applied: Params? = null
    private var rate = 0.0
    private var gain = 1.0
    private var count = 0
    private val b0 = DoubleArray(MAX_BANDS)
    private val b1 = DoubleArray(MAX_BANDS)
    private val b2 = DoubleArray(MAX_BANDS)
    private val a1 = DoubleArray(MAX_BANDS)
    private val a2 = DoubleArray(MAX_BANDS)
    private val z1 = DoubleArray(MAX_BANDS * MAX_CHANNELS)
    private val z2 = DoubleArray(MAX_BANDS * MAX_CHANNELS)

    fun set(
        gainDb: Float,
        bands: List<EqualizerBand>,
    ) {
        val n = minOf(bands.size, MAX_BANDS)
        asked.value = Params(gainDb, FloatArray(n) { bands[it].frequencyHz }, FloatArray(n) { bands[it].gainDb })
    }

    /** An audio mix running these effects on [track], or null when the tap cannot be made. */
    fun mix(track: AVAssetTrack): AVAudioMix? =
        memScoped {
            val self = StableRef.create(this@IosAudioEffects)
            val callbacks = alloc<MTAudioProcessingTapCallbacks>()
            callbacks.version = kMTAudioProcessingTapCallbacksVersion_0
            callbacks.clientInfo = self.asCPointer()
            callbacks.init = staticCFunction(::tapInit)
            callbacks.finalize = staticCFunction(::tapFinalize)
            callbacks.prepare = staticCFunction(::tapPrepare)
            callbacks.unprepare = staticCFunction(::tapUnprepare)
            callbacks.process = staticCFunction(::tapProcess)
            val tap = alloc<MTAudioProcessingTapRefVar>()
            val status =
                MTAudioProcessingTapCreate(
                    kCFAllocatorDefault,
                    callbacks.ptr,
                    kMTAudioProcessingTapCreationFlag_PostEffects,
                    tap.ptr,
                )
            val ref = tap.value
            if (status != 0 || ref == null) {
                self.dispose()
                return null
            }
            // The tap took its own reference to us in init (finalize disposes it).
            self.dispose()
            val params = AVMutableAudioMixInputParameters.audioMixInputParametersWithTrack(track)
            params.setAudioTapProcessor(ref)
            CFRelease(ref)
            AVMutableAudioMix.audioMix().apply { setInputParameters(listOf(params)) }
        }

    internal fun prepare(format: AudioStreamBasicDescription) {
        // Only 32-bit float PCM is processed (what AVFoundation hands a tap); anything else passes.
        val float32 =
            format.mFormatID == kAudioFormatLinearPCM &&
                format.mFormatFlags and kAudioFormatFlagIsFloat != 0u &&
                format.mBitsPerChannel == FLOAT_BITS
        rate = if (float32) format.mSampleRate else 0.0
        applied = null
    }

    @Suppress("MagicNumber") // dBFS: 20 log10, floored at -100
    internal fun process(buffers: AudioBufferList) {
        if (rate <= 0.0) return
        update()
        var sum = 0.0
        var samples = 0L
        var channel = 0
        for (b in 0 until buffers.mNumberBuffers.toInt()) {
            val buffer = buffers.mBuffers[b]
            val stride = buffer.mNumberChannels.toInt().coerceAtLeast(1)
            val frames = buffer.mDataByteSize.toInt() / Float.SIZE_BYTES / stride
            val data = buffer.mData?.reinterpret<FloatVar>() ?: continue
            for (c in 0 until stride) {
                if (channel >= MAX_CHANNELS) break
                sum += channel(data, frames, stride, c, channel)
                samples += frames
                channel++
            }
        }
        if (samples == 0L) return
        val rms = sqrt(sum / samples)
        levelDb = if (rms > 0.0) max(-100.0, 20.0 * log10(rms)).toFloat() else -100f
    }

    private fun channel(
        data: CPointer<FloatVar>,
        frames: Int,
        stride: Int,
        offset: Int,
        channel: Int,
    ): Double {
        var sum = 0.0
        for (i in 0 until frames) {
            val at = i * stride + offset
            var x = data[at].toDouble()
            for (k in 0 until count) {
                val z = k * MAX_CHANNELS + channel
                val y = b0[k] * x + z1[z]
                z1[z] = b1[k] * x - a1[k] * y + z2[z]
                z2[z] = b2[k] * x - a2[k] * y
                x = y
            }
            x *= gain
            data[at] = x.toFloat()
            sum += x * x
        }
        return sum
    }

    // The parameters asked for, from this buffer on.
    @Suppress("MagicNumber") // the RBJ cookbook's peaking filter
    private fun update() {
        val p = asked.value
        if (p === applied) return
        applied = p
        gain = 10.0.pow(p.gainDb / 20.0)
        count = 0
        for (i in p.hz.indices) {
            val hz = p.hz[i].toDouble()
            val db = p.db[i].toDouble()
            if (db == 0.0 || hz <= 0.0 || hz >= rate / 2) continue
            val a = 10.0.pow(db / 40.0)
            val w0 = 2.0 * PI * hz / rate
            val alpha = sin(w0) / (2.0 * Q)
            val a0 = 1.0 + alpha / a
            b0[count] = (1.0 + alpha * a) / a0
            b1[count] = (-2.0 * cos(w0)) / a0
            b2[count] = (1.0 - alpha * a) / a0
            a1[count] = (-2.0 * cos(w0)) / a0
            a2[count] = (1.0 - alpha / a) / a0
            for (c in 0 until MAX_CHANNELS) {
                z1[count * MAX_CHANNELS + c] = 0.0
                z2[count * MAX_CHANNELS + c] = 0.0
            }
            count++
        }
    }

    private companion object {
        const val MAX_BANDS = 16
        const val MAX_CHANNELS = 8
        const val FLOAT_BITS = 32u
        const val Q = 1.41
    }
}

private fun effectsOf(tap: MTAudioProcessingTapRef?): IosAudioEffects? =
    tap?.let { MTAudioProcessingTapGetStorage(it) }?.asStableRef<IosAudioEffects>()?.get()

@Suppress("UNUSED_PARAMETER")
private fun tapInit(
    tap: MTAudioProcessingTapRef?,
    clientInfo: COpaquePointer?,
    storage: CPointer<COpaquePointerVar>?,
) {
    val effects = clientInfo?.asStableRef<IosAudioEffects>()?.get() ?: return
    // The tap's own reference, disposed by finalize.
    storage?.pointed?.value = StableRef.create(effects).asCPointer()
}

private fun tapFinalize(tap: MTAudioProcessingTapRef?) {
    tap?.let { MTAudioProcessingTapGetStorage(it) }?.asStableRef<IosAudioEffects>()?.dispose()
}

@Suppress("UNUSED_PARAMETER")
private fun tapPrepare(
    tap: MTAudioProcessingTapRef?,
    maxFrames: Long,
    format: CPointer<AudioStreamBasicDescription>?,
) {
    format?.pointed?.let { effectsOf(tap)?.prepare(it) }
}

@Suppress("UNUSED_PARAMETER")
private fun tapUnprepare(tap: MTAudioProcessingTapRef?) = Unit

@Suppress("UNUSED_PARAMETER", "LongParameterList")
private fun tapProcess(
    tap: MTAudioProcessingTapRef?,
    frames: Long,
    flags: UInt,
    buffers: CPointer<AudioBufferList>?,
    framesOut: CPointer<CMItemCountVar>?,
    flagsOut: CPointer<MTAudioProcessingTapFlagsVar>?,
) {
    if (tap == null || buffers == null) return
    if (MTAudioProcessingTapGetSourceAudio(tap, frames, buffers, flagsOut, null, framesOut) != 0) return
    if ((framesOut?.pointed?.value ?: 0L) <= 0L) return
    effectsOf(tap)?.process(buffers.pointed)
}
