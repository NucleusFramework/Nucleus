@file:Suppress("MagicNumber")

@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.mediaplayer.ios

import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.engine.demuxed.AudioCodec
import dev.nucleusframework.mediaplayer.engine.demuxed.AudioTrackConfig
import dev.nucleusframework.mediaplayer.engine.demuxed.SampleRenderer
import dev.nucleusframework.mediaplayer.engine.demuxed.SampleRendererListener
import dev.nucleusframework.mediaplayer.engine.demuxed.VideoCodec
import dev.nucleusframework.mediaplayer.engine.demuxed.VideoTrackConfig
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointed
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readValue
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toLong
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.AVFoundation.AVAudioTimePitchAlgorithmSpectral
import platform.AVFoundation.AVAudioTimePitchAlgorithmVarispeed
import platform.AVFoundation.AVSampleBufferAudioRenderer
import platform.AVFoundation.AVSampleBufferRenderSynchronizer
import platform.AVFoundation.addRenderer
import platform.AVFoundation.audioTimePitchAlgorithm
import platform.AVFoundation.currentTime
import platform.AVFoundation.removeRenderer
import platform.AVFoundation.volume
import platform.AudioToolbox.AudioConverterDispose
import platform.AudioToolbox.AudioConverterFillComplexBuffer
import platform.AudioToolbox.AudioConverterNew
import platform.AudioToolbox.AudioConverterRef
import platform.AudioToolbox.AudioConverterRefVar
import platform.AudioToolbox.AudioConverterReset
import platform.AudioToolbox.AudioConverterSetProperty
import platform.AudioToolbox.AudioFormatGetProperty
import platform.AudioToolbox.kAudioConverterDecompressionMagicCookie
import platform.AudioToolbox.kAudioFormatProperty_FormatInfo
import platform.CoreAudioTypes.AudioBufferList
import platform.CoreAudioTypes.AudioChannelLayout
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.AudioStreamPacketDescription
import platform.CoreAudioTypes.kAppleLosslessFormatFlag_16BitSourceData
import platform.CoreAudioTypes.kAppleLosslessFormatFlag_20BitSourceData
import platform.CoreAudioTypes.kAppleLosslessFormatFlag_24BitSourceData
import platform.CoreAudioTypes.kAppleLosslessFormatFlag_32BitSourceData
import platform.CoreAudioTypes.kAudioChannelLayoutTag_DiscreteInOrder
import platform.CoreAudioTypes.kAudioChannelLayoutTag_Mono
import platform.CoreAudioTypes.kAudioChannelLayoutTag_Stereo
import platform.CoreAudioTypes.kAudioFormatAC3
import platform.CoreAudioTypes.kAudioFormatEnhancedAC3
import platform.CoreAudioTypes.kAudioFormatFLAC
import platform.CoreAudioTypes.kAudioFormatFlagIsBigEndian
import platform.CoreAudioTypes.kAudioFormatFlagIsFloat
import platform.CoreAudioTypes.kAudioFormatFlagIsPacked
import platform.CoreAudioTypes.kAudioFormatFlagIsSignedInteger
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.CoreAudioTypes.kAudioFormatMPEGLayer3
import platform.CoreAudioTypes.kAudioFormatOpus
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreMedia.CMAudioFormatDescriptionCreate
import platform.CoreMedia.CMAudioSampleBufferCreateReadyWithPacketDescriptions
import platform.CoreMedia.CMBlockBufferCreateWithMemoryBlock
import platform.CoreMedia.CMBlockBufferRefVar
import platform.CoreMedia.CMBlockBufferReplaceDataBytes
import platform.CoreMedia.CMFormatDescriptionRef
import platform.CoreMedia.CMFormatDescriptionRefVar
import platform.CoreMedia.CMSampleBufferCreateReady
import platform.CoreMedia.CMSampleBufferCreateReadyWithImageBuffer
import platform.CoreMedia.CMSampleBufferGetSampleAttachmentsArray
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMSampleBufferRefVar
import platform.CoreMedia.CMSampleTimingInfo
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeConvertScale
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMVideoFormatDescriptionCreate
import platform.CoreMedia.CMVideoFormatDescriptionCreateForImageBuffer
import platform.CoreMedia.CMVideoFormatDescriptionCreateFromH264ParameterSets
import platform.CoreMedia.CMVideoFormatDescriptionCreateFromHEVCParameterSets
import platform.CoreMedia.kCMBlockBufferAssureMemoryNowFlag
import platform.CoreMedia.kCMSampleAttachmentKey_DisplayImmediately
import platform.CoreMedia.kCMTimeInvalid
import platform.CoreMedia.kCMTimeRoundingMethod_RoundHalfAwayFromZero
import platform.CoreMedia.kCMVideoCodecType_AV1
import platform.CoreMedia.kCMVideoCodecType_VP9
import platform.CoreVideo.CVImageBufferRef
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferRetain
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.create
import platform.VideoToolbox.VTDecodeInfoFlags
import platform.VideoToolbox.VTDecompressionOutputCallbackRecord
import platform.VideoToolbox.VTDecompressionSessionCreate
import platform.VideoToolbox.VTDecompressionSessionDecodeFrame
import platform.VideoToolbox.VTDecompressionSessionInvalidate
import platform.VideoToolbox.VTDecompressionSessionRef
import platform.VideoToolbox.VTDecompressionSessionRefVar
import platform.VideoToolbox.VTDecompressionSessionWaitForAsynchronousFrames
import platform.VideoToolbox.kVTDecodeFrame_EnableAsynchronousDecompression
import platform.VideoToolbox.kVTDecodeInfo_FrameDropped
import platform.darwin.OSStatus
import platform.posix.RTLD_DEFAULT
import platform.posix.dlsym
import kotlin.concurrent.Volatile
import kotlin.math.roundToLong

/**
 * iOS [SampleRenderer]: video decoded by VideoToolbox into BGRA pixel buffers and shown by the
 * output's `AVSampleBufferDisplayLayer` (each frame displayed at once: the session decides when),
 * sound decoded by AudioToolbox into float PCM, run through [IosAudioEffects] and played by an
 * `AVSampleBufferAudioRenderer` on an `AVSampleBufferRenderSynchronizer`, whose time is the clock.
 * The same pipeline as `nucleus_sample_renderer_macos.m`.
 */
@Suppress("TooManyFunctions", "MagicNumber", "LargeClass")
internal class IosSampleRenderer(
    private val listener: SampleRendererListener,
    private val output: IosSampleVideoOutput?,
) : SampleRenderer {
    private val self = StableRef.create(this)

    // The session primes the sound itself and keeps only so much ahead of a stopped clock: a rate
    // change held until AVFoundation deems that enough would never come.
    private val sync = AVSampleBufferRenderSynchronizer().apply { delaysRateChangeUntilHasSufficientMediaData = false }
    private var audio: AVSampleBufferAudioRenderer? = null
    private val effects = IosAudioEffects()
    private var volume = 1f
    private var preservesPitch = true

    @Volatile private var released = false

    // Video.
    private var vt: VTDecompressionSessionRef? = null
    private var videoFormat: CMFormatDescriptionRef? = null

    // Audio.
    private var converter: AudioConverterRef? = null
    private val inFormat = nativeHeap.alloc<AudioStreamBasicDescription>()
    private val outFormat = nativeHeap.alloc<AudioStreamBasicDescription>()
    private var pcmFormat: CMFormatDescriptionRef? = null
    private var pcmInput = false
    private var trimFrames = 0
    private val pcm = nativeHeap.allocArray<FloatVar>(PCM_CAPACITY_SAMPLES)
    private val packetDescription = nativeHeap.alloc<AudioStreamPacketDescription>()
    private var packet: CPointer<ByteVar>? = null
    private var packetCapacity = 0
    private var packetSize = 0
    private var packetUsed = true

    // ---- Video ----

    override fun configureVideo(config: VideoTrackConfig?): String? {
        tearDownVideo()
        if (config == null) return null
        if (output == null) return "no video output"
        return memScoped {
            val format = alloc<CMFormatDescriptionRefVar>()
            val status: OSStatus =
                when (config.codec) {
                    VideoCodec.H264, VideoCodec.HEVC -> {
                        val sets = config.parameterSets.take(MAX_PARAMETER_SETS)
                        if (sets.isEmpty()) return@memScoped "no parameter sets"
                        val pointers = allocArray<CPointerVar<UByteVar>>(sets.size)
                        val sizes = allocArray<platform.posix.size_tVar>(sets.size)
                        sets.forEachIndexed { i, set ->
                            val copy = allocArray<UByteVar>(set.size)
                            set.forEachIndexed { j, b -> copy[j] = b.toUByte() }
                            pointers[i] = copy
                            sizes[i] = set.size.convert()
                        }
                        if (config.codec == VideoCodec.H264) {
                            CMVideoFormatDescriptionCreateFromH264ParameterSets(
                                null,
                                sets.size.convert(),
                                pointers,
                                sizes,
                                4,
                                format.ptr,
                            )
                        } else {
                            CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                                null,
                                sets.size.convert(),
                                pointers,
                                sizes,
                                4,
                                null,
                                format.ptr,
                            )
                        }
                    }
                    VideoCodec.VP9, VideoCodec.AV1 -> {
                        val type = if (config.codec == VideoCodec.VP9) kCMVideoCodecType_VP9 else kCMVideoCodecType_AV1
                        registerSupplementalDecoder(type)
                        val atoms =
                            config.codecRecord?.let {
                                mapOf<Any?, Any?>(
                                    (if (config.codec == VideoCodec.VP9) "vpcC" else "av1C") to it.toNSData(),
                                )
                            }
                        val extensions: CFDictionaryRef? =
                            atoms?.let {
                                CFBridgingRetain(
                                    mapOf<Any?, Any?>(SAMPLE_DESCRIPTION_ATOMS to it),
                                )?.reinterpret()
                            }
                        try {
                            CMVideoFormatDescriptionCreate(
                                null,
                                type,
                                config.width,
                                config.height,
                                extensions,
                                format.ptr,
                            )
                        } finally {
                            extensions?.let { CFRelease(it) }
                        }
                    }
                    VideoCodec.VP8 -> return@memScoped "VP8 has no decoder on iOS"
                    VideoCodec.MPEG4, VideoCodec.MPEG2, VideoCodec.VC1, VideoCodec.WMV3 ->
                        return@memScoped "${config.codec} has no decoder on iOS"
                }
            if (status != OK || format.value == null) return@memScoped "format description: $status"
            val attributes: CFDictionaryRef? =
                CFBridgingRetain(
                    mapOf<Any?, Any?>(
                        "PixelFormatType" to kCVPixelFormatType_32BGRA,
                        "IOSurfaceProperties" to emptyMap<Any?, Any?>(),
                    ),
                )?.reinterpret()
            val callback = alloc<VTDecompressionOutputCallbackRecord>()
            callback.decompressionOutputCallback = staticCFunction(::vtOutput)
            callback.decompressionOutputRefCon = self.asCPointer()
            val session = alloc<VTDecompressionSessionRefVar>()
            val created = VTDecompressionSessionCreate(null, format.value, null, attributes, callback.ptr, session.ptr)
            attributes?.let { CFRelease(it) }
            if (created != OK || session.value == null) {
                CFRelease(format.value)
                return@memScoped "no decoder ($created)"
            }
            videoFormat = format.value
            vt = session.value
            null
        }
    }

    override fun decodeVideo(
        data: ByteArray,
        presentationUs: Long,
        keyFrame: Boolean,
        token: Long,
    ) {
        val session = vt
        if (session == null) {
            listener.onDecodeFailed(token, "no video decoder")
            return
        }
        val status =
            memScoped {
                val sample = sampleBuffer(data, videoFormat, presentationUs, 1_000_000) ?: return@memScoped -1
                val info = alloc<UIntVar>()
                val decoded =
                    VTDecompressionSessionDecodeFrame(
                        session,
                        sample,
                        kVTDecodeFrame_EnableAsynchronousDecompression,
                        token.toCPointer<CPointed>(),
                        info.ptr,
                    )
                CFRelease(sample)
                decoded
            }
        if (status != OK) listener.onDecodeFailed(token, "decode: $status")
    }

    override fun flushVideo() {
        vt?.let { VTDecompressionSessionWaitForAsynchronousFrames(it) }
    }

    private fun tearDownVideo() {
        vt?.let {
            VTDecompressionSessionWaitForAsynchronousFrames(it)
            VTDecompressionSessionInvalidate(it)
            CFRelease(it)
        }
        vt = null
        videoFormat?.let { CFRelease(it) }
        videoFormat = null
    }

    internal fun onDecoded(
        status: OSStatus,
        flags: VTDecodeInfoFlags,
        image: CVImageBufferRef?,
        pts: CValue<CMTime>,
        token: Long,
    ) {
        if (status != OK || image == null || flags and kVTDecodeInfo_FrameDropped != 0u) {
            listener.onDecodeFailed(token, "frame not decoded: $status")
            return
        }
        CVPixelBufferRetain(image)
        listener.onFrameDecoded(image.rawValue.toLong(), micros(pts), token)
    }

    override fun presentFrame(frame: Any) {
        val buffer = (frame as Long).toCPointer<CPointed>()?.reinterpret<cnames.structs.__CVBuffer>() ?: return
        output?.show(buffer, displaySampleBuffer(buffer))
        CVPixelBufferRelease(buffer)
    }

    override fun releaseFrame(frame: Any) {
        CVPixelBufferRelease((frame as Long).toCPointer<CPointed>()?.reinterpret())
    }

    /** [buffer] wrapped for the display layer, marked to be shown at once; null when it cannot be. */
    private fun displaySampleBuffer(buffer: CVPixelBufferRef): CMSampleBufferRef? =
        memScoped {
            val format = alloc<CMFormatDescriptionRefVar>()
            if (CMVideoFormatDescriptionCreateForImageBuffer(null, buffer, format.ptr) != OK) return@memScoped null
            val timing = alloc<CMSampleTimingInfo>()
            timing.duration.copy(kCMTimeInvalid)
            timing.presentationTimeStamp.copy(kCMTimeInvalid)
            timing.decodeTimeStamp.copy(kCMTimeInvalid)
            val sample = alloc<CMSampleBufferRefVar>()
            val status = CMSampleBufferCreateReadyWithImageBuffer(null, buffer, format.value, timing.ptr, sample.ptr)
            CFRelease(format.value)
            val ref = sample.value ?: return@memScoped null
            if (status != OK) {
                CFRelease(ref)
                return@memScoped null
            }
            val attachments = CMSampleBufferGetSampleAttachmentsArray(ref, true)
            if (attachments != null && CFArrayGetCount(attachments) > 0) {
                val dict: CFMutableDictionaryRef? = CFArrayGetValueAtIndex(attachments, 0)?.reinterpret()
                CFDictionarySetValue(dict, kCMSampleAttachmentKey_DisplayImmediately, kCFBooleanTrue)
            }
            ref
        }

    // ---- Audio ----

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    override fun configureAudio(config: AudioTrackConfig?): String? {
        tearDownAudioDecoder()
        if (config == null) return null
        val cookie: ByteArray?
        inFormat.reset()
        inFormat.mSampleRate = config.sampleRate.toDouble()
        inFormat.mChannelsPerFrame = config.channels.convert()
        pcmInput = false
        when (config.codec) {
            AudioCodec.AAC -> {
                inFormat.mFormatID = kAudioFormatMPEG4AAC
                inFormat.mFramesPerPacket = 1024u
                cookie = config.magicCookie?.let(::esdsCookie)
            }
            AudioCodec.MP3 -> {
                inFormat.mFormatID = kAudioFormatMPEGLayer3
                inFormat.mFramesPerPacket = 1152u
                cookie = null
            }
            AudioCodec.OPUS -> {
                inFormat.mFormatID = kAudioFormatOpus
                inFormat.mSampleRate = 48_000.0
                inFormat.mFramesPerPacket = 960u
                cookie = null
            }
            AudioCodec.FLAC -> {
                inFormat.mFormatID = kAudioFormatFLAC
                config.magicCookie?.takeIf { it.size >= 8 + 14 }?.let { c ->
                    // STREAMINFO (after "fLaC" and its block header): the maximum block size is a
                    // packet's frames, the bits per sample the source flag; AudioToolbox needs both.
                    fun u(i: Int) = c[8 + i].toInt() and 0xFF
                    inFormat.mFramesPerPacket = (u(2) shl 8 or u(3)).toUInt()
                    val bits = ((u(12) and 1) shl 4 or (u(13) shr 4)) + 1
                    inFormat.mFormatFlags =
                        when {
                            bits <= 16 -> kAppleLosslessFormatFlag_16BitSourceData
                            bits <= 20 -> kAppleLosslessFormatFlag_20BitSourceData
                            bits <= 24 -> kAppleLosslessFormatFlag_24BitSourceData
                            else -> kAppleLosslessFormatFlag_32BitSourceData
                        }.toUInt()
                }
                // 'dfLa': version and flags, then the metadata blocks after "fLaC".
                cookie = config.magicCookie?.takeIf { it.size > 4 }?.let { ByteArray(4) + it.copyOfRange(4, it.size) }
            }
            AudioCodec.AC3, AudioCodec.EAC3 -> {
                inFormat.mFormatID = if (config.codec == AudioCodec.AC3) kAudioFormatAC3 else kAudioFormatEnhancedAC3
                inFormat.mFramesPerPacket = 1536u
                cookie = null
            }
            AudioCodec.PCM_S16LE, AudioCodec.PCM_S16BE, AudioCodec.PCM_S24LE, AudioCodec.PCM_F32LE -> {
                val bits =
                    when (config.codec) {
                        AudioCodec.PCM_S24LE -> 24u
                        AudioCodec.PCM_F32LE -> 32u
                        else -> 16u
                    }
                inFormat.mFormatID = kAudioFormatLinearPCM
                inFormat.mFormatFlags =
                    (
                        if (config.codec ==
                            AudioCodec.PCM_F32LE
                        ) {
                            kAudioFormatFlagIsFloat
                        } else {
                            kAudioFormatFlagIsSignedInteger
                        }
                    ) or
                    kAudioFormatFlagIsPacked or
                    (if (config.codec == AudioCodec.PCM_S16BE) kAudioFormatFlagIsBigEndian else 0u)
                inFormat.mBitsPerChannel = bits
                inFormat.mBytesPerFrame = bits / 8u * config.channels.toUInt()
                inFormat.mBytesPerPacket = inFormat.mBytesPerFrame
                inFormat.mFramesPerPacket = 1u
                pcmInput = true
                cookie = null
            }
            AudioCodec.VORBIS -> return "Vorbis has no decoder on Apple platforms"
        }
        if (cookie != null) {
            // AudioToolbox completes the description from the cookie (HE-AAC's rate, FLAC's bits).
            memScoped {
                val filled = alloc<AudioStreamBasicDescription>()
                filled.copy(inFormat)
                val size = alloc<UIntVar>().apply { value = sizeOf<AudioStreamBasicDescription>().convert() }
                val status =
                    cookie.usePinned {
                        AudioFormatGetProperty(
                            kAudioFormatProperty_FormatInfo,
                            cookie.size.convert(),
                            it.addressOf(0),
                            size.ptr,
                            filled.ptr,
                        )
                    }
                if (status == OK && filled.mSampleRate > 0 && filled.mChannelsPerFrame > 0u) inFormat.copy(filled)
            }
        }
        val channels = inFormat.mChannelsPerFrame
        outFormat.reset()
        outFormat.mSampleRate = inFormat.mSampleRate
        outFormat.mFormatID = kAudioFormatLinearPCM
        outFormat.mFormatFlags = kAudioFormatFlagIsFloat or kAudioFormatFlagIsPacked
        outFormat.mChannelsPerFrame = channels
        outFormat.mBitsPerChannel = 32u
        outFormat.mBytesPerFrame = 4u * channels
        outFormat.mBytesPerPacket = outFormat.mBytesPerFrame
        outFormat.mFramesPerPacket = 1u
        return memScoped {
            val ref = alloc<AudioConverterRefVar>()
            val status = AudioConverterNew(inFormat.ptr, outFormat.ptr, ref.ptr)
            if (status != OK || ref.value == null) return@memScoped "no audio decoder ($status)"
            if (cookie != null) {
                cookie.usePinned {
                    AudioConverterSetProperty(
                        ref.value,
                        kAudioConverterDecompressionMagicCookie,
                        cookie.size.convert(),
                        it.addressOf(0),
                    )
                }
            }
            val layout = alloc<AudioChannelLayout>()
            layout.mChannelLayoutTag =
                when (channels) {
                    1u -> kAudioChannelLayoutTag_Mono
                    2u -> kAudioChannelLayoutTag_Stereo
                    else -> kAudioChannelLayoutTag_DiscreteInOrder or channels
                }
            val description = alloc<CMFormatDescriptionRefVar>()
            val created =
                CMAudioFormatDescriptionCreate(
                    null,
                    outFormat.ptr,
                    sizeOf<AudioChannelLayout>().convert(),
                    layout.ptr,
                    0u,
                    null,
                    null,
                    description.ptr,
                )
            if (created != OK) {
                AudioConverterDispose(ref.value)
                return@memScoped "PCM format: $created"
            }
            converter = ref.value
            pcmFormat = description.value
            trimFrames = config.encoderDelayFrames
            effects.prepare(outFormat)
            if (audio == null) {
                audio =
                    AVSampleBufferAudioRenderer().also {
                        it.volume = volume
                        it.audioTimePitchAlgorithm = pitchAlgorithm()
                        sync.addRenderer(it)
                    }
            }
            null
        }
    }

    override fun queueAudio(
        data: ByteArray,
        presentationUs: Long,
    ) {
        val ref = converter ?: return
        val renderer = audio ?: return
        if (data.isEmpty()) return
        if (packetCapacity < data.size) {
            packet?.let { nativeHeap.free(it) }
            packetCapacity = data.size * 2
            packet = nativeHeap.allocArray(packetCapacity)
        }
        data.usePinned { platform.posix.memcpy(packet, it.addressOf(0), data.size.convert()) }
        packetSize = data.size
        packetUsed = false
        val channels = outFormat.mChannelsPerFrame.toInt().coerceAtLeast(1)
        val capacity = PCM_CAPACITY_SAMPLES / channels
        var total = 0
        memScoped {
            val list = alloc<AudioBufferList>()
            val frames = alloc<UIntVar>()
            while (total < capacity) {
                frames.value = (capacity - total).convert()
                list.mNumberBuffers = 1u
                list.mBuffers[0].mNumberChannels = channels.convert()
                list.mBuffers[0].mDataByteSize = (frames.value * outFormat.mBytesPerFrame)
                list.mBuffers[0].mData = pcm + total * channels
                val status =
                    AudioConverterFillComplexBuffer(
                        ref,
                        staticCFunction(::converterInput),
                        self.asCPointer(),
                        frames.ptr,
                        list.ptr,
                        null,
                    )
                total += frames.value.toInt()
                if (status == NO_MORE_DATA || frames.value == 0u || status != OK) break
            }
        }
        if (total == 0) return
        var start: CPointer<FloatVar> = pcm
        if (trimFrames > 0 && presentationUs == 0L) {
            // The decoder's pre-roll (Opus pre-skip) is not part of the media.
            val trim = minOf(trimFrames, total)
            start = (pcm + trim * channels)!!
            total -= trim
            if (total == 0) return
        }
        memScoped {
            val list = alloc<AudioBufferList>()
            list.mNumberBuffers = 1u
            list.mBuffers[0].mNumberChannels = channels.convert()
            list.mBuffers[0].mDataByteSize = (total * channels * 4).convert()
            list.mBuffers[0].mData = start
            effects.process(list)
        }
        val size = total * channels * 4
        val sample =
            memScoped {
                val block = alloc<CMBlockBufferRefVar>()
                var status =
                    CMBlockBufferCreateWithMemoryBlock(
                        null,
                        null,
                        size.convert(),
                        null,
                        null,
                        0u,
                        size.convert(),
                        kCMBlockBufferAssureMemoryNowFlag,
                        block.ptr,
                    )
                if (status == OK) status = CMBlockBufferReplaceDataBytes(start, block.value, 0u, size.convert())
                val out = alloc<CMSampleBufferRefVar>()
                val rate = outFormat.mSampleRate
                if (status == OK) {
                    status =
                        CMAudioSampleBufferCreateReadyWithPacketDescriptions(
                            null,
                            block.value,
                            pcmFormat,
                            total.convert(),
                            CMTimeMake((presentationUs * rate / 1e6).roundToLong(), rate.toInt()),
                            null,
                            out.ptr,
                        )
                }
                block.value?.let { CFRelease(it) }
                if (status == OK) out.value else null
            } ?: return
        renderer.enqueueSampleBuffer(sample)
        CFRelease(sample)
    }

    internal fun nextPacket(
        packets: CPointer<UIntVar>?,
        data: CPointer<AudioBufferList>?,
        descriptions: CPointer<CPointerVar<AudioStreamPacketDescription>>?,
    ): OSStatus {
        if (packetUsed || packet == null || data == null || packets == null) {
            packets?.pointed?.value = 0u
            return NO_MORE_DATA
        }
        val list = data.pointed
        list.mNumberBuffers = 1u
        list.mBuffers[0].mData = packet
        list.mBuffers[0].mDataByteSize = packetSize.convert()
        list.mBuffers[0].mNumberChannels = inFormat.mChannelsPerFrame
        if (pcmInput) {
            packets.pointed.value = (packetSize.toUInt() / inFormat.mBytesPerPacket.coerceAtLeast(1u))
        } else {
            packets.pointed.value = 1u
            if (descriptions != null) {
                packetDescription.mStartOffset = 0
                packetDescription.mVariableFramesInPacket = 0u
                packetDescription.mDataByteSize = packetSize.convert()
                descriptions.pointed.value = packetDescription.ptr
            }
        }
        packetUsed = true
        return OK
    }

    override fun flushAudio() {
        audio?.flush()
        converter?.let { AudioConverterReset(it) }
    }

    private fun tearDownAudioDecoder() {
        converter?.let { AudioConverterDispose(it) }
        converter = null
        pcmFormat?.let { CFRelease(it) }
        pcmFormat = null
        audio?.flush()
    }

    // ---- Clock and output ----

    override fun setClock(
        timeUs: Long,
        rate: Float,
    ) = sync.setRate(rate, CMTimeMake(timeUs, 1_000_000))

    override val clockUs: Long get() = micros(sync.currentTime())

    override fun setVolume(volume: Float) {
        this.volume = volume
        audio?.volume = volume
    }

    override fun setPreservesPitch(preserves: Boolean) {
        preservesPitch = preserves
        audio?.audioTimePitchAlgorithm = pitchAlgorithm()
    }

    private fun pitchAlgorithm() =
        if (preservesPitch) AVAudioTimePitchAlgorithmSpectral else AVAudioTimePitchAlgorithmVarispeed

    override fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) = effects.set(loudnessGainDb, bands)

    override val outputLevelDb: Float? get() = effects.levelDb.takeUnless { it.isNaN() }

    override fun release() {
        if (released) return
        released = true
        tearDownVideo()
        sync.setRate(0f, sync.currentTime())
        audio?.let {
            it.flush()
            sync.removeRenderer(it, kCMTimeInvalid.readValue(), null)
        }
        audio = null
        tearDownAudioDecoder()
        output?.clear()
        nativeHeap.free(pcm)
        packet?.let { nativeHeap.free(it) }
        nativeHeap.free(inFormat)
        nativeHeap.free(outFormat)
        nativeHeap.free(packetDescription)
        self.dispose()
    }

    private companion object {
        const val PCM_CAPACITY_SAMPLES = 65_536 * 8
        const val MAX_PARAMETER_SETS = 16
        const val NO_MORE_DATA: OSStatus = 0x6E6D6E64 // 'nmnd'
        const val SAMPLE_DESCRIPTION_ATOMS = "SampleDescriptionExtensionAtoms"
    }
}

private const val OK: OSStatus = 0

private fun vtOutput(
    refCon: COpaquePointer?,
    frameRefCon: COpaquePointer?,
    status: OSStatus,
    flags: VTDecodeInfoFlags,
    image: CVImageBufferRef?,
    pts: CValue<CMTime>,
    @Suppress("UNUSED_PARAMETER") duration: CValue<CMTime>,
) {
    val renderer = refCon?.asStableRef<IosSampleRenderer>()?.get() ?: return
    renderer.onDecoded(status, flags, image, pts, frameRefCon.toLong())
}

private fun converterInput(
    @Suppress("UNUSED_PARAMETER") converter: AudioConverterRef?,
    packets: CPointer<UIntVar>?,
    data: CPointer<AudioBufferList>?,
    descriptions: CPointer<CPointerVar<AudioStreamPacketDescription>>?,
    user: COpaquePointer?,
): OSStatus = user?.asStableRef<IosSampleRenderer>()?.get()?.nextPacket(packets, data, descriptions) ?: -1

private fun micros(time: CValue<CMTime>): Long =
    time.useContents {
        if (timescale <=
            0
        ) {
            0L
        } else {
            CMTimeConvertScale(time, 1_000_000, kCMTimeRoundingMethod_RoundHalfAwayFromZero).useContents { value }
        }
    }

private fun AudioStreamBasicDescription.reset() {
    mSampleRate = 0.0
    mFormatID = 0u
    mFormatFlags = 0u
    mBytesPerPacket = 0u
    mFramesPerPacket = 0u
    mBytesPerFrame = 0u
    mChannelsPerFrame = 0u
    mBitsPerChannel = 0u
    mReserved = 0u
}

private fun AudioStreamBasicDescription.copy(from: AudioStreamBasicDescription) {
    mSampleRate = from.mSampleRate
    mFormatID = from.mFormatID
    mFormatFlags = from.mFormatFlags
    mBytesPerPacket = from.mBytesPerPacket
    mFramesPerPacket = from.mFramesPerPacket
    mBytesPerFrame = from.mBytesPerFrame
    mChannelsPerFrame = from.mChannelsPerFrame
    mBitsPerChannel = from.mBitsPerChannel
    mReserved = from.mReserved
}

private fun CMTime.copy(from: CMTime) {
    value = from.value
    timescale = from.timescale
    flags = from.flags
    epoch = from.epoch
}

/** One compressed sample in a ready `CMSampleBuffer` (caller releases), or null. */
private fun kotlinx.cinterop.MemScope.sampleBuffer(
    data: ByteArray,
    format: CMFormatDescriptionRef?,
    presentation: Long,
    timescale: Int,
): CMSampleBufferRef? {
    val block = alloc<CMBlockBufferRefVar>()
    var status =
        CMBlockBufferCreateWithMemoryBlock(
            null,
            null,
            data.size.convert(),
            null,
            null,
            0u,
            data.size.convert(),
            kCMBlockBufferAssureMemoryNowFlag,
            block.ptr,
        )
    if (status ==
        OK
    ) {
        status =
            data.usePinned { CMBlockBufferReplaceDataBytes(it.addressOf(0), block.value, 0u, data.size.convert()) }
    }
    val timing = alloc<CMSampleTimingInfo>()
    timing.duration.copy(kCMTimeInvalid)
    CMTimeMake(presentation, timescale).useContents { timing.presentationTimeStamp.copy(this) }
    timing.decodeTimeStamp.copy(kCMTimeInvalid)
    val size = alloc<platform.posix.size_tVar>().apply { value = data.size.convert() }
    val sample = alloc<CMSampleBufferRefVar>()
    if (status ==
        OK
    ) {
        status = CMSampleBufferCreateReady(null, block.value, format, 1, 1, timing.ptr, 1, size.ptr, sample.ptr)
    }
    block.value?.let { CFRelease(it) }
    return if (status == OK) sample.value else null
}

/**
 * `VTRegisterSupplementalVideoDecoderIfAvailable` (VP9 / AV1 software decoders), iOS 26.2+: looked
 * up at run time, so the app still loads on an older iOS (where VP9 then has no decoder).
 */
private fun registerSupplementalDecoder(type: UInt) {
    val symbol = dlsym(RTLD_DEFAULT, "VTRegisterSupplementalVideoDecoderIfAvailable") ?: return
    symbol.reinterpret<CFunction<(UInt) -> Unit>>().invoke(type)
}

private fun ByteArray.toNSData(): NSData = usePinned { NSData.create(bytes = it.addressOf(0), length = size.convert()) }

/**
 * An MPEG-4 ES descriptor around an AAC AudioSpecificConfig: the magic cookie AudioToolbox's AAC
 * decoder takes (what an `esds` box holds after its version and flags).
 */
private fun esdsCookie(asc: ByteArray): ByteArray {
    fun descriptor(
        tag: Int,
        payload: ByteArray,
    ): ByteArray {
        val n = payload.size
        return byteArrayOf(
            tag.toByte(),
            (0x80 or ((n shr 21) and 0x7F)).toByte(),
            (0x80 or ((n shr 14) and 0x7F)).toByte(),
            (0x80 or ((n shr 7) and 0x7F)).toByte(),
            (n and 0x7F).toByte(),
        ) + payload
    }
    val decoderConfig = byteArrayOf(0x40, 0x15) + ByteArray(11) + descriptor(0x05, asc) // AAC, audio stream
    return descriptor(0x03, ByteArray(3) + descriptor(0x04, decoderConfig) + descriptor(0x06, byteArrayOf(0x02)))
}
