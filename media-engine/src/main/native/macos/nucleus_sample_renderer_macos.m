// macOS sample renderer of the demuxed sessions (Matroska / WebM, Ogg, FLV: containers AVPlayer
// refuses; demuxed in Kotlin by DemuxedPlaybackSession): video decoded by VideoToolbox into BGRA
// IOSurface-backed pixel buffers and drawn by Metal into the session's IOSurface (frame_target.m),
// sound decoded by AudioToolbox, run through the audio effects and played by an
// AVSampleBufferAudioRenderer on an AVSampleBufferRenderSynchronizer, whose time is the clock.
//
// Rules (docs/internals/media-player.md, "Demuxed containers"):
//  - Renderers are registry ids; every call but the frame callbacks comes from the session's
//    control loop, one at a time, and release() comes last.
//  - Decoded frames go to the JVM as retained CVPixelBufferRefs (onFrameDecoded) from
//    VideoToolbox's thread; the JVM hands each back once, to present or to release.
//  - flushVideo() and release() wait for the frames in flight: none arrives after they return.

#import <AVFoundation/AVFoundation.h>
#import <AudioToolbox/AudioToolbox.h>
#import <CoreMedia/CoreMedia.h>
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>
#include <jni.h>
#include "../jni/nucleus_media_engine_jni.h"
#include <math.h>
#include <stdatomic.h>

#include "audio_effects_dsp.h"
#include "frame_target.h"
#include "nucleus_jni.h"
#include "sample_renderer.h"

// Kotlin's VideoCodec and AudioCodec ordinals (engine/demuxed/SampleRenderer.kt).
enum { V_H264, V_HEVC, V_VP8, V_VP9, V_AV1 };
enum { A_AAC, A_MP3, A_OPUS, A_FLAC, A_VORBIS, A_AC3, A_EAC3, A_PCM_S16LE, A_PCM_S16BE, A_PCM_S24LE, A_PCM_F32LE };

#define PCM_CAPACITY_FRAMES 65536
#define NO_MORE_DATA 'nmnd'

#define RTRACE(...)                                 \
    do {                                            \
        if (nmTrace()) {                            \
            fprintf(stderr, "[media-macos-demux] "); \
            fprintf(stderr, __VA_ARGS__);           \
            fprintf(stderr, "\n");                  \
        }                                           \
    } while (0)

static jclass g_bridge;
static jmethodID g_onFrameDecoded, g_onDecodeFailed, g_onTexture, g_onFrame;
static atomic_int g_live;
static NSMutableDictionary<NSNumber *, id> *g_renderers;

BOOL nmSampleRendererOnLoad(JNIEnv *e) {
    jclass local = (*e)->FindClass(e, "dev/nucleusframework/mediaplayer/macos/MacSampleBridge");
    if (!local) {
        // An older JVM side without the demuxed engine: the AVPlayer backend still loads.
        nucleus_jni_clear_exception(e);
        g_renderers = [NSMutableDictionary dictionary];
        return YES;
    }
    g_bridge = (*e)->NewGlobalRef(e, local);
    (*e)->DeleteLocalRef(e, local);
    g_onFrameDecoded = (*e)->GetStaticMethodID(e, g_bridge, "onFrameDecoded", "(JJJJ)V");
    g_onDecodeFailed = (*e)->GetStaticMethodID(e, g_bridge, "onDecodeFailed", "(JJLjava/lang/String;)V");
    g_onTexture = (*e)->GetStaticMethodID(e, g_bridge, "onTexture", "(JJII)V");
    g_onFrame = (*e)->GetStaticMethodID(e, g_bridge, "onFrame", "(J)V");
    g_renderers = [NSMutableDictionary dictionary];
    return g_onFrameDecoded && g_onDecodeFailed && g_onTexture && g_onFrame;
}

int nmSampleRendererLive(void) { return atomic_load(&g_live); }

static long long micros(CMTime t) {
    if (!CMTIME_IS_NUMERIC(t)) return 0;
    return CMTimeConvertScale(t, 1000000, kCMTimeRoundingMethod_RoundHalfAwayFromZero).value;
}

static NSString *osStatus(OSStatus s) {
    const UInt32 be = CFSwapInt32HostToBig((UInt32)s);
    char c[5] = {0};
    memcpy(c, &be, 4);
    BOOL printable = YES;
    for (int i = 0; i < 4; i++) printable &= c[i] >= 32 && c[i] < 127;
    return printable ? [NSString stringWithFormat:@"%d ('%s')", (int)s, c] : [NSString stringWithFormat:@"%d", (int)s];
}

static void reportFailure(jlong rid, jlong token, NSString *message) {
    JNIEnv *e = nmEnv();
    if (!e || !g_bridge) return;
    jstring m = (*e)->NewStringUTF(e, message.UTF8String);
    (*e)->CallStaticVoidMethod(e, g_bridge, g_onDecodeFailed, rid, token, m);
    nucleus_jni_clear_exception(e);
    if (m) (*e)->DeleteLocalRef(e, m);
}

// An MPEG-4 ES descriptor around an AAC AudioSpecificConfig: the magic cookie AudioToolbox's AAC
// decoder takes (what an 'esds' box holds after its version and flags).
static NSData *esdsCookie(NSData *asc) {
    NSMutableData *d = [NSMutableData data];
    void (^descriptor)(uint8_t, NSData *) = ^(uint8_t tag, NSData *payload) {
        const uint32_t n = (uint32_t)payload.length;
        const uint8_t header[5] = {tag, 0x80 | ((n >> 21) & 0x7F), 0x80 | ((n >> 14) & 0x7F), 0x80 | ((n >> 7) & 0x7F),
                                   n & 0x7F};
        [d appendBytes:header length:5];
        [d appendData:payload];
    };
    NSMutableData *decoderConfig = [NSMutableData data];
    const uint8_t config[13] = {0x40, 0x15, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};  // AAC, audio stream
    [decoderConfig appendBytes:config length:sizeof config];
    NSMutableData *specific = [NSMutableData data];
    {
        NSMutableData *saved = d;
        d = specific;
        descriptor(0x05, asc);
        d = saved;
    }
    [decoderConfig appendData:specific];
    NSMutableData *es = [NSMutableData data];
    const uint8_t esHeader[3] = {0, 0, 0};  // ES_ID, flags
    [es appendBytes:esHeader length:3];
    {
        NSMutableData *saved = d;
        d = es;
        descriptor(0x04, decoderConfig);
        const uint8_t sl = 0x02;
        descriptor(0x06, [NSData dataWithBytes:&sl length:1]);
        d = saved;
    }
    descriptor(0x03, es);
    return d;
}

@interface NMSampleRenderer : NSObject
@end

static void vtOutput(void *refCon, void *frameRefCon, OSStatus status, VTDecodeInfoFlags flags, CVImageBufferRef image,
                     CMTime pts, CMTime duration);
static OSStatus converterInput(AudioConverterRef converter, UInt32 *packets, AudioBufferList *data,
                               AudioStreamPacketDescription **descriptions, void *user);

@implementation NMSampleRenderer {
@public
    jlong _rid;
    BOOL _released;
    BOOL _withVideo;
    NMFrameTarget *_frames;

    // Video.
    VTDecompressionSessionRef _vt;
    CMVideoFormatDescriptionRef _videoFormat;
    atomic_long _videoErrors;

    // Audio.
    AVSampleBufferRenderSynchronizer *_sync;
    AVSampleBufferAudioRenderer *_audio;
    AudioConverterRef _converter;
    AudioStreamBasicDescription _in;
    AudioStreamBasicDescription _out;
    CMAudioFormatDescriptionRef _pcmFormat;
    BOOL _pcmInput;
    int _trimFrames;
    float *_pcm;
    AudioEffects *_effects;
    float _volume;
    BOOL _preservesPitch;
    // The packet converterInput hands over.
    const void *_packet;
    UInt32 _packetSize;
    BOOL _packetUsed;
    AudioStreamPacketDescription _packetDescription;
}

- (instancetype)initWithId:(jlong)rid video:(BOOL)video {
    if ((self = [super init])) {
        _rid = rid;
        _withVideo = video;
        _sync = [AVSampleBufferRenderSynchronizer new];
        // The session primes the sound itself and keeps only so much ahead of a stopped clock:
        // a rate change held until AVFoundation deems that enough would never come.
        if (@available(macOS 11.3, *)) _sync.delaysRateChangeUntilHasSufficientMediaData = NO;
        _effects = audioEffectsCreate();
        _volume = 1.0f;
        _preservesPitch = YES;
        atomic_fetch_add(&g_live, 1);
    }
    return self;
}

// ---- Video ----

- (NSString *)configureVideoCodec:(int)codec
                            width:(int)width
                           height:(int)height
                    parameterSets:(NSArray<NSData *> *)sets
                           record:(NSData *)record {
    [self tearDownVideo];
    if (codec < 0) return nil;
    if (!_frames) {
        _frames = [NMFrameTarget new];
        if (!_frames) return @"No Metal device";
    }
    OSStatus status = noErr;
    CMVideoFormatDescriptionRef format = NULL;
    if (codec == V_H264 || codec == V_HEVC) {
        const NSUInteger count = sets.count;
        if (count == 0) return @"no parameter sets";
        const uint8_t *pointers[16];
        size_t sizes[16];
        const NSUInteger n = MIN(count, 16u);
        for (NSUInteger i = 0; i < n; i++) {
            pointers[i] = sets[i].bytes;
            sizes[i] = sets[i].length;
        }
        status = codec == V_H264
                     ? CMVideoFormatDescriptionCreateFromH264ParameterSets(NULL, n, pointers, sizes, 4, &format)
                     : CMVideoFormatDescriptionCreateFromHEVCParameterSets(NULL, n, pointers, sizes, 4, NULL, &format);
    } else if (codec == V_VP9 || codec == V_AV1) {
        CMVideoCodecType type = codec == V_VP9 ? kCMVideoCodecType_VP9 : kCMVideoCodecType_AV1;
        if (@available(macOS 11.0, *)) VTRegisterSupplementalVideoDecoderIfAvailable(type);
        if (!VTIsHardwareDecodeSupported(type)) {
            // Software decoders may still exist; VTDecompressionSessionCreate says.
            RTRACE("no hardware decoder for %s", codec == V_VP9 ? "VP9" : "AV1");
        }
        NSDictionary *extensions = record ? @{
            (id)kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms :
                @{codec == V_VP9 ? @"vpcC" : @"av1C" : record}
        }
                                          : nil;
        status = CMVideoFormatDescriptionCreate(NULL, type, width, height, (__bridge CFDictionaryRef)extensions, &format);
    } else {
        return [NSString stringWithFormat:@"%@ has no decoder on macOS", codec == V_VP8 ? @"VP8" : [NSString stringWithFormat:@"video codec %d", codec]];
    }
    if (status != noErr || !format) return [NSString stringWithFormat:@"format description: %@", osStatus(status)];
    NSDictionary *attributes = @{
        (id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
        (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
        (id)kCVPixelBufferMetalCompatibilityKey : @YES,
    };
    VTDecompressionOutputCallbackRecord callback = {vtOutput, (__bridge void *)self};
    VTDecompressionSessionRef session = NULL;
    status = VTDecompressionSessionCreate(NULL, format, NULL, (__bridge CFDictionaryRef)attributes, &callback, &session);
    if (status != noErr || !session) {
        CFRelease(format);
        return [NSString stringWithFormat:@"no decoder (%@)", osStatus(status)];
    }
    _videoFormat = format;
    _vt = session;
    RTRACE("renderer %lld: video codec %d %dx%d", (long long)_rid, codec, width, height);
    return nil;
}

- (void)decode:(const void *)bytes length:(size_t)length pts:(long long)ptsUs token:(jlong)token {
    if (!_vt) {
        reportFailure(_rid, token, @"no video decoder");
        return;
    }
    CMBlockBufferRef block = NULL;
    OSStatus status = CMBlockBufferCreateWithMemoryBlock(NULL, NULL, length, NULL, NULL, 0, length,
                                                         kCMBlockBufferAssureMemoryNowFlag, &block);
    if (status == noErr) status = CMBlockBufferReplaceDataBytes(bytes, block, 0, length);
    CMSampleBufferRef sample = NULL;
    if (status == noErr) {
        CMSampleTimingInfo timing = {kCMTimeInvalid, CMTimeMake(ptsUs, 1000000), kCMTimeInvalid};
        status = CMSampleBufferCreateReady(NULL, block, _videoFormat, 1, 1, &timing, 1, &length, &sample);
    }
    if (block) CFRelease(block);
    if (status == noErr) {
        VTDecodeInfoFlags info = 0;
        status = VTDecompressionSessionDecodeFrame(_vt, sample, kVTDecodeFrame_EnableAsynchronousDecompression,
                                                   (void *)(intptr_t)token, &info);
    }
    if (sample) CFRelease(sample);
    if (status != noErr) reportFailure(_rid, token, [NSString stringWithFormat:@"decode: %@", osStatus(status)]);
}

- (void)flushVideo {
    if (_vt) VTDecompressionSessionWaitForAsynchronousFrames(_vt);
}

- (void)tearDownVideo {
    if (_vt) {
        VTDecompressionSessionWaitForAsynchronousFrames(_vt);
        VTDecompressionSessionInvalidate(_vt);
        CFRelease(_vt);
        _vt = NULL;
    }
    if (_videoFormat) {
        CFRelease(_videoFormat);
        _videoFormat = NULL;
    }
}

- (void)present:(CVPixelBufferRef)buffer env:(JNIEnv *)e {
    BOOL announced = NO;
    const BOOL drawn = _frames && [_frames draw:buffer announced:&announced];
    CVPixelBufferRelease(buffer);
    if (!drawn || !g_bridge) return;
    if (announced) {
        IOSurfaceRef surface = _frames.surface;
        (*e)->CallStaticVoidMethod(e, g_bridge, g_onTexture, _rid, (jlong)(intptr_t)surface,
                                   (jint)IOSurfaceGetWidth(surface), (jint)IOSurfaceGetHeight(surface));
        nucleus_jni_clear_exception(e);
    }
    (*e)->CallStaticVoidMethod(e, g_bridge, g_onFrame, _rid);
    nucleus_jni_clear_exception(e);
}

// ---- Audio ----

- (NSString *)configureAudioCodec:(int)codec
                             rate:(int)rate
                         channels:(int)channels
                           cookie:(NSData *)cookie
                            delay:(int)delay {
    [self tearDownAudioDecoder];
    if (codec < 0) return nil;
    AudioStreamBasicDescription in = {0};
    in.mSampleRate = rate;
    in.mChannelsPerFrame = (UInt32)channels;
    NSData *magic = nil;
    _pcmInput = NO;
    switch (codec) {
        case A_AAC:
            in.mFormatID = kAudioFormatMPEG4AAC;
            in.mFramesPerPacket = 1024;
            if (cookie) magic = esdsCookie(cookie);
            break;
        case A_MP3:
            in.mFormatID = kAudioFormatMPEGLayer3;
            in.mFramesPerPacket = 1152;
            break;
        case A_OPUS:
            in.mFormatID = kAudioFormatOpus;
            in.mSampleRate = 48000;  // Opus always decodes at 48 kHz
            in.mFramesPerPacket = 960;
            break;
        case A_FLAC:
            in.mFormatID = kAudioFormatFLAC;
            if (cookie.length >= 8 + 14) {
                // STREAMINFO (after "fLaC" and its block header): the maximum block size is a
                // packet's frames, the bits per sample the source flag; AudioToolbox needs both.
                const uint8_t *si = (const uint8_t *)cookie.bytes + 8;
                in.mFramesPerPacket = (UInt32)(si[2] << 8 | si[3]);
                const int bits = ((si[12] & 1) << 4 | si[13] >> 4) + 1;
                in.mFormatFlags = bits <= 16 ? kAppleLosslessFormatFlag_16BitSourceData
                                  : bits <= 20 ? kAppleLosslessFormatFlag_20BitSourceData
                                  : bits <= 24 ? kAppleLosslessFormatFlag_24BitSourceData
                                               : kAppleLosslessFormatFlag_32BitSourceData;
            }
            if (cookie.length > 4) {
                // 'dfLa' (FLACSpecificBox): version and flags, then the metadata blocks after "fLaC".
                NSMutableData *box = [NSMutableData dataWithLength:4];
                [box appendData:[cookie subdataWithRange:NSMakeRange(4, cookie.length - 4)]];
                magic = box;
            }
            break;
        case A_AC3:
            in.mFormatID = kAudioFormatAC3;
            in.mFramesPerPacket = 1536;
            break;
        case A_EAC3:
            in.mFormatID = kAudioFormatEnhancedAC3;
            in.mFramesPerPacket = 1536;
            break;
        case A_PCM_S16LE:
        case A_PCM_S16BE:
        case A_PCM_S24LE:
        case A_PCM_F32LE: {
            const UInt32 bits = codec == A_PCM_S24LE ? 24 : codec == A_PCM_F32LE ? 32 : 16;
            in.mFormatID = kAudioFormatLinearPCM;
            in.mFormatFlags = (codec == A_PCM_F32LE ? kAudioFormatFlagIsFloat : kAudioFormatFlagIsSignedInteger) |
                              kAudioFormatFlagIsPacked | (codec == A_PCM_S16BE ? kAudioFormatFlagIsBigEndian : 0);
            in.mBitsPerChannel = bits;
            in.mBytesPerFrame = bits / 8 * (UInt32)channels;
            in.mBytesPerPacket = in.mBytesPerFrame;
            in.mFramesPerPacket = 1;
            _pcmInput = YES;
            break;
        }
        default:
            return codec == A_VORBIS ? @"Vorbis has no decoder on Apple platforms" : @"unsupported audio codec";
    }
    if (magic) {
        // Let AudioToolbox complete the description from the cookie (HE-AAC's doubled rate, FLAC's bits).
        AudioStreamBasicDescription filled = in;
        UInt32 size = sizeof filled;
        if (AudioFormatGetProperty(kAudioFormatProperty_FormatInfo, (UInt32)magic.length, magic.bytes, &size, &filled) ==
                noErr &&
            filled.mSampleRate > 0 && filled.mChannelsPerFrame > 0) {
            in = filled;
        }
    }
    AudioStreamBasicDescription out = {0};
    out.mSampleRate = in.mSampleRate;
    out.mFormatID = kAudioFormatLinearPCM;
    out.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
    out.mChannelsPerFrame = in.mChannelsPerFrame;
    out.mBitsPerChannel = 32;
    out.mBytesPerFrame = 4 * in.mChannelsPerFrame;
    out.mBytesPerPacket = out.mBytesPerFrame;
    out.mFramesPerPacket = 1;
    AudioConverterRef converter = NULL;
    OSStatus status = AudioConverterNew(&in, &out, &converter);
    if (status != noErr || !converter) return [NSString stringWithFormat:@"no audio decoder (%@)", osStatus(status)];
    if (magic) {
        status = AudioConverterSetProperty(converter, kAudioConverterDecompressionMagicCookie, (UInt32)magic.length,
                                           magic.bytes);
        if (status != noErr) RTRACE("magic cookie refused: %s", osStatus(status).UTF8String);
    }
    CMAudioFormatDescriptionRef pcmFormat = NULL;
    AudioChannelLayout layout = {0};
    layout.mChannelLayoutTag = out.mChannelsPerFrame == 1 ? kAudioChannelLayoutTag_Mono
                               : out.mChannelsPerFrame == 2 ? kAudioChannelLayoutTag_Stereo
                                                            : kAudioChannelLayoutTag_DiscreteInOrder | out.mChannelsPerFrame;
    status = CMAudioFormatDescriptionCreate(NULL, &out, sizeof layout, &layout, 0, NULL, NULL, &pcmFormat);
    if (status != noErr) {
        AudioConverterDispose(converter);
        return [NSString stringWithFormat:@"PCM format: %@", osStatus(status)];
    }
    _converter = converter;
    _in = in;
    _out = out;
    _pcmFormat = pcmFormat;
    _trimFrames = delay;
    if (!_pcm) _pcm = malloc(sizeof(float) * PCM_CAPACITY_FRAMES * 8);
    if (!_audio) {
        _audio = [AVSampleBufferAudioRenderer new];
        _audio.volume = _volume;
        _audio.audioTimePitchAlgorithm =
            _preservesPitch ? AVAudioTimePitchAlgorithmSpectral : AVAudioTimePitchAlgorithmVarispeed;
        [_sync addRenderer:_audio];
    }
    RTRACE("renderer %lld: audio codec %d %.0f Hz x%u", (long long)_rid, codec, in.mSampleRate,
           (unsigned)in.mChannelsPerFrame);
    return nil;
}

- (void)queueAudio:(const void *)bytes length:(UInt32)length pts:(long long)ptsUs {
    if (!_converter || !_audio || length == 0) return;
    const int channels = (int)_out.mChannelsPerFrame;
    const UInt32 capacity = PCM_CAPACITY_FRAMES * 8 / (UInt32)MAX(channels, 1);
    _packet = bytes;
    _packetSize = length;
    _packetUsed = NO;
    UInt32 total = 0;
    while (total < capacity) {
        UInt32 frames = capacity - total;
        AudioBufferList list;
        list.mNumberBuffers = 1;
        list.mBuffers[0].mNumberChannels = (UInt32)channels;
        list.mBuffers[0].mDataByteSize = frames * _out.mBytesPerFrame;
        list.mBuffers[0].mData = _pcm + (size_t)total * (size_t)channels;
        const OSStatus status = AudioConverterFillComplexBuffer(_converter, converterInput, (__bridge void *)self,
                                                                &frames, &list, NULL);
        total += frames;
        if (status == NO_MORE_DATA || frames == 0) break;
        if (status != noErr) {
            RTRACE("audio decode: %s", osStatus(status).UTF8String);
            break;
        }
    }
    _packet = NULL;
    if (total == 0) return;
    float *pcm = _pcm;
    long long start = ptsUs;
    if (_trimFrames > 0 && ptsUs == 0) {
        // The decoder's pre-roll (Opus pre-skip) is not part of the media.
        const UInt32 trim = MIN((UInt32)_trimFrames, total);
        pcm += (size_t)trim * (size_t)channels;
        total -= trim;
        if (total == 0) return;
    }
    audioEffectsProcessInterleaved(_effects, pcm, total, channels, _out.mSampleRate);
    const size_t size = (size_t)total * _out.mBytesPerFrame;
    CMBlockBufferRef block = NULL;
    OSStatus status =
        CMBlockBufferCreateWithMemoryBlock(NULL, NULL, size, NULL, NULL, 0, size, kCMBlockBufferAssureMemoryNowFlag, &block);
    if (status == noErr) status = CMBlockBufferReplaceDataBytes(pcm, block, 0, size);
    CMSampleBufferRef sample = NULL;
    if (status == noErr) {
        const CMTime pts = CMTimeMake(llround((double)start * _out.mSampleRate / 1e6), (int32_t)_out.mSampleRate);
        status = CMAudioSampleBufferCreateReadyWithPacketDescriptions(NULL, block, _pcmFormat, total, pts, NULL, &sample);
    }
    if (block) CFRelease(block);
    if (status == noErr && sample) {
        [_audio enqueueSampleBuffer:sample];
        if (_audio.status == AVQueuedSampleBufferRenderingStatusFailed) {
            RTRACE("audio renderer failed: %s", _audio.error.localizedDescription.UTF8String);
        }
    }
    if (sample) CFRelease(sample);
}

- (void)flushAudio {
    [_audio flush];
    if (_converter) AudioConverterReset(_converter);
}

- (void)tearDownAudioDecoder {
    if (_converter) {
        AudioConverterDispose(_converter);
        _converter = NULL;
    }
    if (_pcmFormat) {
        CFRelease(_pcmFormat);
        _pcmFormat = NULL;
    }
    [_audio flush];
}

// ---- Clock and output ----

- (void)setClock:(long long)us rate:(float)rate {
    [_sync setRate:rate time:CMTimeMake(us, 1000000)];
}

- (long long)clock {
    return micros(_sync.currentTime);
}

- (void)setVolume:(float)volume {
    _volume = volume;
    _audio.volume = volume;
}

- (void)setPreservesPitch:(BOOL)preserves {
    _preservesPitch = preserves;
    _audio.audioTimePitchAlgorithm = preserves ? AVAudioTimePitchAlgorithmSpectral : AVAudioTimePitchAlgorithmVarispeed;
}

- (void)releaseRenderer {
    if (_released) return;
    _released = YES;
    [self tearDownVideo];
    [_sync setRate:0 time:_sync.currentTime];
    if (_audio) {
        [_audio flush];
        [_sync removeRenderer:_audio atTime:kCMTimeInvalid completionHandler:nil];
        _audio = nil;
    }
    [self tearDownAudioDecoder];
    free(_pcm);
    _pcm = NULL;
    [_frames invalidate];
    _frames = nil;
    audioEffectsRelease(_effects);
    _effects = NULL;
    atomic_fetch_sub(&g_live, 1);
}

@end

static void vtOutput(void *refCon, void *frameRefCon, OSStatus status, VTDecodeInfoFlags flags, CVImageBufferRef image,
                     CMTime pts, CMTime duration) {
    NMSampleRenderer *r = (__bridge NMSampleRenderer *)refCon;
    const jlong token = (jlong)(intptr_t)frameRefCon;
    if (status != noErr || !image || (flags & kVTDecodeInfo_FrameDropped)) {
        reportFailure(r->_rid, token, [NSString stringWithFormat:@"frame not decoded: %@", osStatus(status)]);
        return;
    }
    JNIEnv *e = nmEnv();
    if (!e || !g_bridge) return;
    CVPixelBufferRetain(image);
    (*e)->CallStaticVoidMethod(e, g_bridge, g_onFrameDecoded, r->_rid, (jlong)(intptr_t)image, (jlong)micros(pts), token);
    nucleus_jni_clear_exception(e);
}

static OSStatus converterInput(AudioConverterRef converter, UInt32 *packets, AudioBufferList *data,
                               AudioStreamPacketDescription **descriptions, void *user) {
    NMSampleRenderer *r = (__bridge NMSampleRenderer *)user;
    if (r->_packetUsed || !r->_packet) {
        *packets = 0;
        return NO_MORE_DATA;
    }
    data->mNumberBuffers = 1;
    data->mBuffers[0].mData = (void *)r->_packet;
    data->mBuffers[0].mDataByteSize = r->_packetSize;
    data->mBuffers[0].mNumberChannels = r->_in.mChannelsPerFrame;
    if (r->_pcmInput) {
        *packets = r->_packetSize / MAX(r->_in.mBytesPerPacket, 1u);
    } else {
        *packets = 1;
        if (descriptions) {
            r->_packetDescription.mStartOffset = 0;
            r->_packetDescription.mVariableFramesInPacket = 0;
            r->_packetDescription.mDataByteSize = r->_packetSize;
            *descriptions = &r->_packetDescription;
        }
    }
    r->_packetUsed = YES;
    return noErr;
}

// ---- JNI ----

static NMSampleRenderer *find(jlong rid) {
    @synchronized(g_renderers) {
        return g_renderers[@(rid)];
    }
}

static NSData *bytesOf(JNIEnv *e, jbyteArray array) {
    if (!array) return nil;
    const jsize n = (*e)->GetArrayLength(e, array);
    NSMutableData *d = [NSMutableData dataWithLength:(NSUInteger)n];
    (*e)->GetByteArrayRegion(e, array, 0, n, d.mutableBytes);
    return d;
}

static jstring refusal(JNIEnv *e, NSString *message) { return message ? (*e)->NewStringUTF(e, message.UTF8String) : NULL; }

#define BRIDGE(name) Java_dev_nucleusframework_mediaplayer_macos_MacSampleBridge_##name

JNIEXPORT jboolean JNICALL BRIDGE(nCreate)(JNIEnv *e, jclass cls, jlong rid, jboolean video) {
    @autoreleasepool {
        NMSampleRenderer *r = [[NMSampleRenderer alloc] initWithId:rid video:video == JNI_TRUE];
        @synchronized(g_renderers) {
            g_renderers[@(rid)] = r;
        }
        return JNI_TRUE;
    }
}

JNIEXPORT jstring JNICALL BRIDGE(nConfigureVideo)(JNIEnv *e, jclass cls, jlong rid, jint codec, jint width, jint height,
                                                  jobjectArray sets, jbyteArray record) {
    @autoreleasepool {
        NMSampleRenderer *r = find(rid);
        if (!r) return refusal(e, @"released");
        NSMutableArray<NSData *> *list = [NSMutableArray array];
        const jsize n = sets ? (*e)->GetArrayLength(e, sets) : 0;
        for (jsize i = 0; i < n; i++) {
            jbyteArray set = (*e)->GetObjectArrayElement(e, sets, i);
            [list addObject:bytesOf(e, set)];
            (*e)->DeleteLocalRef(e, set);
        }
        return refusal(e, [r configureVideoCodec:codec width:width height:height parameterSets:list record:bytesOf(e, record)]);
    }
}

JNIEXPORT jstring JNICALL BRIDGE(nConfigureAudio)(JNIEnv *e, jclass cls, jlong rid, jint codec, jint rate, jint channels,
                                                  jbyteArray cookie, jint delay) {
    @autoreleasepool {
        NMSampleRenderer *r = find(rid);
        if (!r) return refusal(e, @"released");
        return refusal(e, [r configureAudioCodec:codec rate:rate channels:channels cookie:bytesOf(e, cookie) delay:delay]);
    }
}

JNIEXPORT void JNICALL BRIDGE(nDecodeVideo)(JNIEnv *e, jclass cls, jlong rid, jbyteArray data, jlong ptsUs, jboolean key,
                                            jlong token) {
    @autoreleasepool {
        NMSampleRenderer *r = find(rid);
        if (!r) return;
        jbyte *bytes = (*e)->GetPrimitiveArrayCritical(e, data, NULL);
        const jsize n = (*e)->GetArrayLength(e, data);
        // Copied into a block buffer before the array is released.
        NSData *copy = [NSData dataWithBytes:bytes length:(NSUInteger)n];
        (*e)->ReleasePrimitiveArrayCritical(e, data, bytes, JNI_ABORT);
        [r decode:copy.bytes length:copy.length pts:ptsUs token:token];
    }
}

JNIEXPORT void JNICALL BRIDGE(nFlushVideo)(JNIEnv *e, jclass cls, jlong rid) {
    @autoreleasepool {
        [find(rid) flushVideo];
    }
}

JNIEXPORT void JNICALL BRIDGE(nPresent)(JNIEnv *e, jclass cls, jlong rid, jlong frame) {
    @autoreleasepool {
        NMSampleRenderer *r = find(rid);
        CVPixelBufferRef buffer = (CVPixelBufferRef)(intptr_t)frame;
        if (!r) {
            CVPixelBufferRelease(buffer);
            return;
        }
        [r present:buffer env:e];
    }
}

JNIEXPORT void JNICALL BRIDGE(nReleaseFrame)(JNIEnv *e, jclass cls, jlong frame) {
    CVPixelBufferRelease((CVPixelBufferRef)(intptr_t)frame);
}

JNIEXPORT void JNICALL BRIDGE(nQueueAudio)(JNIEnv *e, jclass cls, jlong rid, jbyteArray data, jlong ptsUs) {
    @autoreleasepool {
        NMSampleRenderer *r = find(rid);
        if (!r) return;
        const jsize n = (*e)->GetArrayLength(e, data);
        NSMutableData *copy = [NSMutableData dataWithLength:(NSUInteger)n];
        (*e)->GetByteArrayRegion(e, data, 0, n, copy.mutableBytes);
        [r queueAudio:copy.bytes length:(UInt32)n pts:ptsUs];
    }
}

JNIEXPORT void JNICALL BRIDGE(nFlushAudio)(JNIEnv *e, jclass cls, jlong rid) {
    @autoreleasepool {
        [find(rid) flushAudio];
    }
}

JNIEXPORT void JNICALL BRIDGE(nSetClock)(JNIEnv *e, jclass cls, jlong rid, jlong us, jfloat rate) {
    @autoreleasepool {
        [find(rid) setClock:us rate:rate];
    }
}

JNIEXPORT jlong JNICALL BRIDGE(nClock)(JNIEnv *e, jclass cls, jlong rid) {
    @autoreleasepool {
        NMSampleRenderer *r = find(rid);
        return r ? [r clock] : 0;
    }
}

JNIEXPORT void JNICALL BRIDGE(nSetVolume)(JNIEnv *e, jclass cls, jlong rid, jfloat volume) {
    @autoreleasepool {
        [find(rid) setVolume:volume];
    }
}

JNIEXPORT void JNICALL BRIDGE(nSetPreservesPitch)(JNIEnv *e, jclass cls, jlong rid, jboolean preserves) {
    @autoreleasepool {
        [find(rid) setPreservesPitch:preserves == JNI_TRUE];
    }
}

JNIEXPORT void JNICALL BRIDGE(nSetAudioEffects)(JNIEnv *e, jclass cls, jlong rid, jfloat gainDb, jfloatArray hz,
                                                jfloatArray db) {
    NMSampleRenderer *r = find(rid);
    if (!r || !r->_effects) return;
    const jsize n = MIN((*e)->GetArrayLength(e, hz), EFFECT_MAX_BANDS);
    float bandHz[EFFECT_MAX_BANDS], bandDb[EFFECT_MAX_BANDS];
    (*e)->GetFloatArrayRegion(e, hz, 0, n, bandHz);
    (*e)->GetFloatArrayRegion(e, db, 0, n, bandDb);
    audioEffectsSet(r->_effects, gainDb, n, bandHz, bandDb);
}

JNIEXPORT jfloat JNICALL BRIDGE(nOutputLevel)(JNIEnv *e, jclass cls, jlong rid) {
    NMSampleRenderer *r = find(rid);
    return r && r->_effects ? audioEffectsLevel(r->_effects) : NAN;
}

JNIEXPORT void JNICALL BRIDGE(nRelease)(JNIEnv *e, jclass cls, jlong rid) {
    @autoreleasepool {
        NMSampleRenderer *r = nil;
        @synchronized(g_renderers) {
            r = g_renderers[@(rid)];
            [g_renderers removeObjectForKey:@(rid)];
        }
        [r releaseRenderer];
    }
}
