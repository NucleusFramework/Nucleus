// macOS backend of the media-player module: one AVPlayer per session, its frames pulled through
// an AVPlayerItemVideoOutput (IOSurface-backed BGRA pixel buffers) and drawn by Metal, with the
// track's rotation applied, into one IOSurface per session that window-runtime's TextureView
// imports on the window's own Metal device. Nothing is copied on the CPU.
//
// Rules (docs/internals/media-player.md, "macOS"):
//  - Sessions are registry ids, never pointers; a call on a released id does nothing.
//  - Every AVFoundation call, every event and every frame runs on the session's serial queue.
//    KVO, notifications and seek completions only hop onto it.
//  - Every event is reported at most once per session and never after release() returned:
//    release() marks the session released on its queue, synchronously.
//  - The IOSurface handed to the JVM is complete when it is announced: each frame is drawn and
//    waited for before onFrame.

#import <AVFoundation/AVFoundation.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <IOSurface/IOSurface.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>

#include "nucleus_jni.h"

// Event codes shared with NativeMediaEvents (Kotlin).
#define EV_BUFFERING_ON 1
#define EV_BUFFERING_OFF 2
#define EV_SEEKED 3
#define EV_ENDED 4
#define EV_VIDEO_SIZE 5
#define EV_LOOPED 6

// Error kinds shared with SessionErrorKind's order.
#define ERR_SOURCE 0
#define ERR_NETWORK 1
#define ERR_CODEC 2
#define ERR_UNKNOWN 3

// How often a session looks for a new frame: well under a 60 fps frame. A paused session with
// nothing to show slows down to IDLE_TICK_NS once ACTIVE_S has passed since its last command.
#define TICK_NS (4 * NSEC_PER_MSEC)
#define IDLE_TICK_NS (50 * NSEC_PER_MSEC)
#define ACTIVE_S 1.0

// ---- JNI ----------------------------------------------------------------------------------

static JavaVM *g_vm;
static jclass g_bridge;
static jmethodID g_onReady, g_onEvent, g_onError, g_onTexture, g_onFrame;
static pthread_key_t g_detachKey;

static void detachThread(void *unused) {
    (void)unused;
    if (g_vm) (*g_vm)->DetachCurrentThread(g_vm);
}

// The calling thread's env. GCD threads are attached once, as daemons, and detached when they exit.
static JNIEnv *env(void) {
    JNIEnv *e = NULL;
    if (!g_vm) return NULL;
    jint status = (*g_vm)->GetEnv(g_vm, (void **)&e, JNI_VERSION_1_8);
    if (status == JNI_OK) return e;
    if (status != JNI_EDETACHED) return NULL;
    if ((*g_vm)->AttachCurrentThreadAsDaemon(g_vm, (void **)&e, NULL) != JNI_OK) return NULL;
    pthread_setspecific(g_detachKey, (void *)1);
    return e;
}

static jstring utf16(JNIEnv *e, NSString *s) {
    if (!s) return NULL;
    NSUInteger n = s.length;
    unichar *buf = malloc(sizeof(unichar) * (n ? n : 1));
    [s getCharacters:buf range:NSMakeRange(0, n)];
    jstring out = (*e)->NewString(e, buf, (jsize)n);
    free(buf);
    return out;
}

static NSString *fromJava(JNIEnv *e, jstring s) {
    const jchar *chars = (*e)->GetStringChars(e, s, NULL);
    NSString *out = [NSString stringWithCharacters:chars length:(NSUInteger)(*e)->GetStringLength(e, s)];
    (*e)->ReleaseStringChars(e, s, chars);
    return out;
}

// NUCLEUS_MEDIA_TRACE=1: every engine event and command on stderr.
static BOOL trace(void) {
    static int on = -1;
    if (on < 0) {
        const char *v = getenv("NUCLEUS_MEDIA_TRACE");
        on = v && v[0] == '1';
    }
    return on == 1;
}
#define TRACE(...)                                  \
    do {                                            \
        if (trace()) {                              \
            fprintf(stderr, "[media-macos] ");      \
            fprintf(stderr, __VA_ARGS__);           \
            fprintf(stderr, "\n");                  \
        }                                           \
    } while (0)

// ---- Metal, shared by every session ------------------------------------------------------------

// One full-screen triangle; the fragment maps a displayed coordinate back to the stored frame
// through the inverse of the track's rotation (preferredTransform), centred on the picture.
static NSString *const kShader =
    @"#include <metal_stdlib>\n"
     "using namespace metal;\n"
     "struct V { float4 position [[position]]; float2 uv; };\n"
     "vertex V vs(uint id [[vertex_id]]) {\n"
     "  float2 p = float2((id << 1) & 2, id & 2);\n"
     "  V v; v.position = float4(p * 2.0 - 1.0, 0.0, 1.0); v.uv = float2(p.x, 1.0 - p.y); return v;\n"
     "}\n"
     "fragment half4 fs(V in [[stage_in]], texture2d<half> frame [[texture(0)]],\n"
     "                  constant float4 &m [[buffer(0)]]) {\n"
     "  constexpr sampler s(coord::normalized, filter::nearest, address::clamp_to_edge);\n"
     "  float2 d = in.uv - 0.5;\n"
     "  float2 src = float2(m.x * d.x + m.y * d.y, m.z * d.x + m.w * d.y) + 0.5;\n"
     "  return half4(frame.sample(s, src).rgb, 1.0h);\n"
     "}\n";

static id<MTLDevice> g_device;
static id<MTLCommandQueue> g_commands;
static id<MTLRenderPipelineState> g_pipeline;

static BOOL ensureMetal(void) {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
        if (!device) return;
        NSError *error = nil;
        id<MTLLibrary> library = [device newLibraryWithSource:kShader options:nil error:&error];
        if (!library) {
            TRACE("shader: %s", error.localizedDescription.UTF8String);
            return;
        }
        MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
        desc.vertexFunction = [library newFunctionWithName:@"vs"];
        desc.fragmentFunction = [library newFunctionWithName:@"fs"];
        desc.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;  // what TextureView imports
        id<MTLRenderPipelineState> pipeline = [device newRenderPipelineStateWithDescriptor:desc error:&error];
        if (!pipeline) {
            TRACE("pipeline: %s", error.localizedDescription.UTF8String);
            return;
        }
        g_device = device;
        g_commands = [device newCommandQueue];
        g_pipeline = pipeline;
    });
    return g_pipeline != nil;
}

// ---- Error classification ----------------------------------------------------------------------

static jint classify(NSError *error) {
    for (NSError *e = error; e; e = e.userInfo[NSUnderlyingErrorKey]) {
        const NSInteger code = e.code;
        if ([e.domain isEqualToString:NSURLErrorDomain]) {
            switch (code) {
            // The server answered (404 is NSURLErrorFileDoesNotExist here) or the URL is unusable.
            case NSURLErrorFileDoesNotExist:
            case NSURLErrorBadServerResponse:
            case NSURLErrorUnsupportedURL:
            case NSURLErrorBadURL:
            case NSURLErrorNoPermissionsToReadFile:
            case NSURLErrorResourceUnavailable:
            case NSURLErrorUserAuthenticationRequired:
            case NSURLErrorFileIsDirectory:
                return ERR_SOURCE;
            default:
                return ERR_NETWORK;
            }
        }
        if ([e.domain isEqualToString:AVFoundationErrorDomain]) {
            switch (code) {
            case AVErrorFileFormatNotRecognized:
            case AVErrorFileFailedToParse:
            case AVErrorFailedToParse:
            case AVErrorNoDataCaptured:
            case AVErrorContentIsUnavailable:
            case AVErrorContentIsNotAuthorized:
                return ERR_SOURCE;
            case AVErrorDecodeFailed:
            case AVErrorDecoderNotFound:
            case AVErrorDecoderTemporarilyUnavailable:
            case AVErrorFormatUnsupported:
                return ERR_CODEC;
            default:
                break;  // AVErrorUnknown and friends: the underlying error says more
            }
        }
        // CoreMedia's HTTP statuses (-12938 is a 404 under an NSURL error, -12939/-12940 others).
        if ([e.domain isEqualToString:NSOSStatusErrorDomain] && code <= -12930 && code >= -12949) return ERR_SOURCE;
    }
    return ERR_UNKNOWN;
}

// ---- Sessions ------------------------------------------------------------------------------------

static void *kStatusContext = &kStatusContext;
static void *kControlContext = &kControlContext;

@interface NMSession : NSObject
- (instancetype)initWithId:(jlong)sid;
- (void)openURL:(NSString *)uri;
- (void)releaseSession;
@end

static NSMutableDictionary<NSNumber *, NMSession *> *g_sessions;
static atomic_int g_live;

static NMSession *find(jlong sid) {
    @synchronized(g_sessions) {
        return g_sessions[@(sid)];
    }
}

@implementation NMSession {
@public
    jlong _sid;
    dispatch_queue_t _queue;
    dispatch_source_t _timer;
    AVPlayer *_player;
    AVPlayerItem *_item;
    AVPlayerItemVideoOutput *_output;
    id _endObserver;
    id _failObserver;
    id _errorLogObserver;
    BOOL _observing;
    BOOL _released;
    BOOL _ready;
    BOOL _errored;
    BOOL _buffering;
    BOOL _looping;
    BOOL _playing;
    BOOL _idle;
    CFTimeInterval _activeUntil;
    float _rate;
    NSUInteger _seekToken;
    atomic_llong _positionMs;
    atomic_llong _presentedMs;  // start of the frame last drawn, rounded up; -1 before the first

    // Displayed picture.
    float _matrix[4];  // displayed -> stored, centred normalised coordinates
    int _displayWidth, _displayHeight;
    CVMetalTextureCacheRef _textureCache;
    IOSurfaceRef _surface;
    id<MTLTexture> _target;
}

- (instancetype)initWithId:(jlong)sid {
    if ((self = [super init])) {
        _sid = sid;
        char label[64];
        snprintf(label, sizeof label, "dev.nucleusframework.mediaplayer.%lld", (long long)sid);
        _queue = dispatch_queue_create(label, DISPATCH_QUEUE_SERIAL);
        _rate = 1.0f;
        atomic_store(&_positionMs, 0);
        atomic_store(&_presentedMs, -1);
        _matrix[0] = 1;
        _matrix[1] = 0;
        _matrix[2] = 0;
        _matrix[3] = 1;
        atomic_fetch_add(&g_live, 1);
    }
    return self;
}

// ---- Events (queue only) ----

- (void)event:(jint)type value:(jlong)value {
    if (_released) return;
    TRACE("event %d %lld session=%lld", type, (long long)value, (long long)_sid);
    JNIEnv *e = env();
    if (!e) return;
    (*e)->CallStaticVoidMethod(e, g_bridge, g_onEvent, _sid, type, value);
    nucleus_jni_clear_exception(e);
}

- (void)fail:(jint)kind message:(NSString *)message {
    if (_released || _errored) return;
    _errored = YES;
    TRACE("error %d %s session=%lld", kind, message.UTF8String, (long long)_sid);
    [self stopTimer];
    JNIEnv *e = env();
    if (!e) return;
    jstring m = utf16(e, message);
    (*e)->CallStaticVoidMethod(e, g_bridge, g_onError, _sid, kind, m);
    nucleus_jni_clear_exception(e);
    if (m) (*e)->DeleteLocalRef(e, m);
}

- (void)failWithError:(NSError *)error {
    NSMutableString *message = [NSMutableString string];
    for (NSError *e = error; e; e = e.userInfo[NSUnderlyingErrorKey]) {
        if (message.length) [message appendString:@" / "];
        [message appendFormat:@"%@ %ld: %@", e.domain, (long)e.code, e.localizedDescription];
    }
    [self fail:classify(error) message:message.length ? message : @"AVFoundation failed with no error"];
}

// ---- Open (queue) ----

- (void)openURL:(NSString *)uri {
    NSURL *url = [uri hasPrefix:@"/"] ? [NSURL fileURLWithPath:uri] : [NSURL URLWithString:uri];
    if (!url) {
        [self fail:ERR_SOURCE message:[NSString stringWithFormat:@"Not a URL or a path: %@", uri]];
        return;
    }
    // AVFoundation reports a missing file as an unspecific AVErrorUnknown: say what it is.
    if (url.isFileURL && ![[NSFileManager defaultManager] fileExistsAtPath:url.path]) {
        [self fail:ERR_SOURCE message:[NSString stringWithFormat:@"No such file: %@", url.path]];
        return;
    }
    if (!ensureMetal()) {
        [self fail:ERR_UNKNOWN message:@"No Metal device"];
        return;
    }
    CVMetalTextureCacheCreate(kCFAllocatorDefault, nil, g_device, nil, &_textureCache);

    // Precise timing: exact durations and frame-exact seeks on every container.
    AVURLAsset *asset = [AVURLAsset URLAssetWithURL:url options:@{AVURLAssetPreferPreciseDurationAndTimingKey : @YES}];
    _item = [AVPlayerItem playerItemWithAsset:asset];
    _output = [[AVPlayerItemVideoOutput alloc] initWithPixelBufferAttributes:@{
        (id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
        (id)kCVPixelBufferMetalCompatibilityKey : @YES,
        (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
    }];
    [_item addOutput:_output];
    _player = [AVPlayer playerWithPlayerItem:_item];
    _player.actionAtItemEnd = AVPlayerActionAtItemEndPause;  // looping is setLooping's
    _player.preventsDisplaySleepDuringVideoPlayback = NO;    // the app decides (energy-manager)

    [_item addObserver:self forKeyPath:@"status" options:NSKeyValueObservingOptionInitial context:kStatusContext];
    [_player addObserver:self forKeyPath:@"timeControlStatus" options:0 context:kControlContext];
    _observing = YES;
    __weak NMSession *weakSelf = self;
    NSNotificationCenter *center = [NSNotificationCenter defaultCenter];
    _endObserver = [center addObserverForName:AVPlayerItemDidPlayToEndTimeNotification
                                       object:_item
                                        queue:nil
                                   usingBlock:^(NSNotification *note) {
                                       NMSession *s = weakSelf;
                                       if (s) dispatch_async(s->_queue, ^{ [s ended]; });
                                   }];
    _failObserver = [center addObserverForName:AVPlayerItemFailedToPlayToEndTimeNotification
                                        object:_item
                                         queue:nil
                                    usingBlock:^(NSNotification *note) {
                                        NMSession *s = weakSelf;
                                        NSError *error = note.userInfo[AVPlayerItemFailedToPlayToEndTimeErrorKey];
                                        if (s) dispatch_async(s->_queue, ^{ [s failWithError:error]; });
                                    }];
    // HLS: a segment the server refuses is only an error log entry; AVPlayer would retry it and
    // stall (or skip it) without ever failing the item.
    _errorLogObserver = [center addObserverForName:AVPlayerItemNewErrorLogEntryNotification
                                            object:_item
                                             queue:nil
                                        usingBlock:^(NSNotification *note) {
                                            NMSession *s = weakSelf;
                                            if (s) dispatch_async(s->_queue, ^{ [s errorLogged]; });
                                        }];

    _timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, _queue);
    dispatch_source_set_timer(_timer, dispatch_time(DISPATCH_TIME_NOW, TICK_NS), TICK_NS, NSEC_PER_MSEC);
    dispatch_source_set_event_handler(_timer, ^{
        NMSession *s = weakSelf;
        if (s) [s tick];
    });
    dispatch_resume(_timer);
}

// Back to the fast poll: a command may bring a new frame (a seek, a play, the first frame).
- (void)wake {
    _activeUntil = CACurrentMediaTime() + ACTIVE_S;
    if (_idle && _timer) {
        _idle = NO;
        dispatch_source_set_timer(_timer, dispatch_time(DISPATCH_TIME_NOW, 0), TICK_NS, NSEC_PER_MSEC);
    }
}

- (void)stopTimer {
    if (_timer) {
        dispatch_source_cancel(_timer);
        _timer = nil;
    }
}

// KVO arrives on whichever thread changed the value: hop to the queue and read there.
- (void)observeValueForKeyPath:(NSString *)keyPath
                      ofObject:(id)object
                        change:(NSDictionary *)change
                       context:(void *)context {
    if (context == kStatusContext) {
        dispatch_async(_queue, ^{ [self statusChanged]; });
    } else if (context == kControlContext) {
        dispatch_async(_queue, ^{ [self controlChanged]; });
    } else {
        [super observeValueForKeyPath:keyPath ofObject:object change:change context:context];
    }
}

- (void)statusChanged {
    if (_released || _errored || !_item) return;
    if (_item.status == AVPlayerItemStatusFailed) {
        [self failWithError:_item.error];
    } else if (_item.status == AVPlayerItemStatusReadyToPlay && !_ready) {
        _ready = YES;
        // The tracks' properties are read below: load them first, then report on the queue.
        AVAsset *asset = _item.asset;
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
        [asset loadValuesAsynchronouslyForKeys:@[ @"tracks", @"duration" ]
                             completionHandler:^{
                                 dispatch_async(self->_queue, ^{ [self reportReady]; });
                             }];
#pragma clang diagnostic pop
    }
}

- (void)errorLogged {
    if (_released || _errored || !_item) return;
    AVPlayerItemErrorLogEvent *event = _item.errorLog.events.lastObject;
    if (!event) return;
    const NSInteger status = event.errorStatusCode;
    TRACE("error log %ld %s %s session=%lld", (long)status, event.errorDomain.UTF8String,
          event.errorComment.UTF8String, (long long)_sid);
    // An HTTP 4xx (as itself, or CoreMedia's -12938 "404" / -12939 / -12940): never retried.
    const BOOL refused = (status >= 400 && status < 500) || (status <= -12938 && status >= -12940);
    if (!refused) return;
    [self fail:ERR_SOURCE
        message:[NSString stringWithFormat:@"HTTP %ld: %@ (%@)", (long)status, event.errorComment ?: @"",
                                           event.URI ?: @""]];
    [_player pause];
}

- (void)controlChanged {
    if (_released || !_ready || !_player) return;
    BOOL waiting = _player.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate &&
                   ![_player.reasonForWaitingToPlay isEqualToString:AVPlayerWaitingWithNoItemToPlayReason];
    if (waiting != _buffering) {
        _buffering = waiting;
        [self event:waiting ? EV_BUFFERING_ON : EV_BUFFERING_OFF value:0];
    }
}

static long long millisUp(CMTime t) {
    if (!CMTIME_IS_NUMERIC(t)) return -1;
    // Rounded up, so the frame containing that millisecond is the frame starting there.
    CMTime ms = CMTimeConvertScale(t, 1000, kCMTimeRoundingMethod_RoundAwayFromZero);
    return ms.value;
}

static long long millisDown(CMTime t) {
    if (!CMTIME_IS_NUMERIC(t)) return 0;
    return CMTimeConvertScale(t, 1000, kCMTimeRoundingMethod_RoundTowardZero).value;
}

- (void)reportReady {
    if (_released || _errored) return;
    [self wake];
    AVAsset *asset = _item.asset;
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
    NSArray<AVAssetTrack *> *videos = [asset tracksWithMediaType:AVMediaTypeVideo];
    NSArray<AVAssetTrack *> *audios = [asset tracksWithMediaType:AVMediaTypeAudio];
    CMTime duration = asset.duration;
#pragma clang diagnostic pop
    // HLS: the asset has no tracks; the item has those of the variant being played, and the
    // duration (indefinite for a live playlist).
    if (videos.count == 0 && audios.count == 0) {
        NSMutableArray<AVAssetTrack *> *v = [NSMutableArray array], *a = [NSMutableArray array];
        for (AVPlayerItemTrack *track in _item.tracks) {
            AVAssetTrack *t = track.assetTrack;
            if ([t.mediaType isEqualToString:AVMediaTypeVideo]) [v addObject:t];
            if ([t.mediaType isEqualToString:AVMediaTypeAudio]) [a addObject:t];
        }
        videos = v;
        audios = a;
        duration = _item.duration;
    }
    const long long durationMs =
        CMTIME_IS_NUMERIC(duration) && !CMTIME_IS_INDEFINITE(duration) ? millisDown(duration) : 0;

    int width = 0, height = 0;
    float fps = 0;
    long long bitrate = 0;
    AVAssetTrack *video = videos.firstObject;
    if (video) {
        // Displayed size: the stored size through the track's rotation (a "rotate 90" landscape
        // track is a portrait video).
        CGSize natural = video.naturalSize;
        // An HLS track may not know its size yet: the item's presentation size does.
        if (natural.width <= 0 || natural.height <= 0) natural = _item.presentationSize;
        const CGAffineTransform t = video.preferredTransform;
        const CGSize shown = CGSizeApplyAffineTransform(natural, t);
        width = (int)llround(fabs(shown.width));
        height = (int)llround(fabs(shown.height));
        // Displayed (u, v) = M (s, t) in centred normalised coordinates, M = [[a, c], [b, d]] once
        // reduced to its signs (rotations and mirrors by quarter turns); the shader needs M^-1 = M^T.
        const float a = t.a > 0.5 ? 1 : t.a < -0.5 ? -1 : 0;
        const float b = t.b > 0.5 ? 1 : t.b < -0.5 ? -1 : 0;
        const float c = t.c > 0.5 ? 1 : t.c < -0.5 ? -1 : 0;
        const float d = t.d > 0.5 ? 1 : t.d < -0.5 ? -1 : 0;
        if (fabsf(a * d - b * c) == 1) {
            _matrix[0] = a;
            _matrix[1] = b;
            _matrix[2] = c;
            _matrix[3] = d;
        }
        if (video.nominalFrameRate > 0) fps = video.nominalFrameRate;
    }
    _displayWidth = width;
    _displayHeight = height;
    int channels = 0, sampleRate = 0;
    AVAssetTrack *audio = audios.firstObject;
    if (audio && audio.formatDescriptions.count > 0) {
        CMAudioFormatDescriptionRef format = (__bridge CMAudioFormatDescriptionRef)audio.formatDescriptions.firstObject;
        const AudioStreamBasicDescription *asbd = CMAudioFormatDescriptionGetStreamBasicDescription(format);
        if (asbd) {
            channels = (int)asbd->mChannelsPerFrame;
            sampleRate = (int)llround(asbd->mSampleRate);
        }
    }
    for (AVAssetTrack *track in [videos arrayByAddingObjectsFromArray:audios]) {
        if (track.estimatedDataRate > 0) bitrate += (long long)track.estimatedDataRate;
    }
    NSString *mime = nil;
    NSURL *url = [asset isKindOfClass:[AVURLAsset class]] ? ((AVURLAsset *)asset).URL : nil;
    if (url.pathExtension.length) mime = [UTType typeWithFilenameExtension:url.pathExtension].preferredMIMEType;

    TRACE("ready session=%lld %lldms %dx%d fps=%g audio=%dch/%dHz", (long long)_sid, durationMs, width, height, fps,
          channels, sampleRate);
    JNIEnv *e = env();
    if (!e) return;
    jstring m = utf16(e, mime);
    (*e)->CallStaticVoidMethod(e, g_bridge, g_onReady, _sid, (jlong)durationMs, (jint)width, (jint)height,
                               (jboolean)(video != nil), (jboolean)(audio != nil), m, (jlong)bitrate, (jfloat)fps,
                               (jint)channels, (jint)sampleRate);
    nucleus_jni_clear_exception(e);
    if (m) (*e)->DeleteLocalRef(e, m);
}

// ---- Frames (queue) ----

- (BOOL)ensureTargetWidth:(int)w height:(int)h announced:(BOOL *)changed {
    if (_surface && (int)IOSurfaceGetWidth(_surface) == w && (int)IOSurfaceGetHeight(_surface) == h) return YES;
    if (_surface) {
        CFRelease(_surface);
        _surface = NULL;
        _target = nil;
    }
    NSDictionary *props = @{
        (id)kIOSurfaceWidth : @(w),
        (id)kIOSurfaceHeight : @(h),
        (id)kIOSurfaceBytesPerElement : @4,
        (id)kIOSurfaceBytesPerRow : @(IOSurfaceAlignProperty(kIOSurfaceBytesPerRow, (size_t)w * 4)),
        (id)kIOSurfacePixelFormat : @((int)'BGRA'),
    };
    _surface = IOSurfaceCreate((__bridge CFDictionaryRef)props);
    if (!_surface) return NO;
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                    width:(NSUInteger)w
                                                                                   height:(NSUInteger)h
                                                                                mipmapped:NO];
    desc.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
    desc.storageMode = MTLStorageModeShared;
    _target = [g_device newTextureWithDescriptor:desc iosurface:_surface plane:0];
    if (!_target) {
        CFRelease(_surface);
        _surface = NULL;
        return NO;
    }
    *changed = YES;
    return YES;
}

- (void)tick {
    if (_released || _errored || !_ready || !_player) return;
    if (!_playing && !_idle && CACurrentMediaTime() > _activeUntil) {
        _idle = YES;
        dispatch_source_set_timer(_timer, dispatch_time(DISPATCH_TIME_NOW, IDLE_TICK_NS), IDLE_TICK_NS,
                                  5 * NSEC_PER_MSEC);
    }
    const CMTime now = _player.currentTime;
    if (CMTIME_IS_NUMERIC(now)) atomic_store(&_positionMs, millisDown(now));

    const CMTime itemTime = [_output itemTimeForHostTime:CACurrentMediaTime()];
    if (![_output hasNewPixelBufferForItemTime:itemTime]) return;
    CMTime pts = kCMTimeInvalid;
    CVPixelBufferRef buffer = [_output copyPixelBufferForItemTime:itemTime itemTimeForDisplay:&pts];
    if (!buffer) return;
    BOOL announced = NO;
    BOOL drawn = [self draw:buffer announced:&announced];
    CVPixelBufferRelease(buffer);
    if (!drawn) return;
    if (CMTIME_IS_NUMERIC(pts)) atomic_store(&_presentedMs, millisUp(pts) < 0 ? 0 : millisUp(pts));

    JNIEnv *e = env();
    if (!e || _released) return;
    if (announced) {
        (*e)->CallStaticVoidMethod(e, g_bridge, g_onTexture, _sid, (jlong)(intptr_t)_surface,
                                   (jint)IOSurfaceGetWidth(_surface), (jint)IOSurfaceGetHeight(_surface));
        nucleus_jni_clear_exception(e);
    }
    (*e)->CallStaticVoidMethod(e, g_bridge, g_onFrame, _sid);
    nucleus_jni_clear_exception(e);
}

- (BOOL)draw:(CVPixelBufferRef)buffer announced:(BOOL *)announced {
    const size_t bw = CVPixelBufferGetWidth(buffer), bh = CVPixelBufferGetHeight(buffer);
    // The stored frame through the rotation: a quarter turn swaps the sides.
    const BOOL swaps = _matrix[0] == 0;
    const int w = (int)(swaps ? bh : bw), h = (int)(swaps ? bw : bh);
    if (w != _displayWidth || h != _displayHeight) {
        // An adaptive stream switched resolution.
        _displayWidth = w;
        _displayHeight = h;
        [self event:EV_VIDEO_SIZE value:((jlong)w << 32) | (jlong)h];
    }
    if (![self ensureTargetWidth:w height:h announced:announced]) return NO;

    CVMetalTextureRef frame = NULL;
    if (CVMetalTextureCacheCreateTextureFromImage(kCFAllocatorDefault, _textureCache, buffer, nil,
                                                  MTLPixelFormatBGRA8Unorm, bw, bh, 0, &frame) != kCVReturnSuccess ||
        !frame) {
        return NO;
    }
    id<MTLTexture> source = CVMetalTextureGetTexture(frame);
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    pass.colorAttachments[0].texture = _target;
    pass.colorAttachments[0].loadAction = MTLLoadActionDontCare;
    pass.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLCommandBuffer> commands = [g_commands commandBuffer];
    id<MTLRenderCommandEncoder> encoder = [commands renderCommandEncoderWithDescriptor:pass];
    [encoder setRenderPipelineState:g_pipeline];
    [encoder setFragmentTexture:source atIndex:0];
    // M^T, row-major: src = M^T d.
    const float inverse[4] = {_matrix[0], _matrix[1], _matrix[2], _matrix[3]};
    [encoder setFragmentBytes:inverse length:sizeof inverse atIndex:0];
    [encoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [encoder endEncoding];
    [commands commit];
    // TextureView copies the surface when it draws: it must hold the whole frame by onFrame.
    [commands waitUntilCompleted];
    CFRelease(frame);
    return commands.status == MTLCommandBufferStatusCompleted;
}

// ---- Transport (queue) ----

- (void)ended {
    if (_released || !_ready || _errored) return;
    [self wake];  // the last frame, or the first one again
    if (_looping) {
        // Gapless as AVFoundation allows: rewound here, without a round trip through the JVM.
        _seekToken++;
        [_player seekToTime:kCMTimeZero toleranceBefore:kCMTimeZero toleranceAfter:kCMTimeZero];
        if (_playing) _player.rate = _rate;
        atomic_store(&_positionMs, 0);
        [self event:EV_LOOPED value:0];
    } else {
        _playing = NO;
        [self event:EV_ENDED value:0];
    }
}

- (void)play {
    [self wake];
    _playing = YES;
    _player.rate = _rate;
}

- (void)pause {
    [self wake];  // the frame the player stops on
    _playing = NO;
    [_player pause];
}

- (void)seek:(long long)ms {
    [self wake];
    const NSUInteger token = ++_seekToken;
    atomic_store(&_positionMs, ms);
    // Zero tolerance: the frame containing the target, not the nearest key frame.
    [_player seekToTime:CMTimeMake(ms, 1000)
          toleranceBefore:kCMTimeZero
           toleranceAfter:kCMTimeZero
        completionHandler:^(BOOL finished) {
            // A newer seek cancels this one (finished = NO): only the latest is answered.
            if (!finished) return;
            dispatch_async(self->_queue, ^{
                if (token == self->_seekToken && !self->_released) [self event:EV_SEEKED value:ms];
            });
        }];
}

- (void)setRate:(float)rate {
    _rate = rate;
    // Setting the rate of a paused AVPlayer starts it: only applied now while playing.
    if (_playing) _player.rate = rate;
}

- (void)setLooping:(BOOL)looping {
    _looping = looping;
    _player.actionAtItemEnd = looping ? AVPlayerActionAtItemEndNone : AVPlayerActionAtItemEndPause;
}

// ---- Release (any thread but the queue) ----

- (void)releaseSession {
    dispatch_sync(_queue, ^{
        if (self->_released) return;
        self->_released = YES;
        [self stopTimer];
        if (self->_observing) {
            [self->_item removeObserver:self forKeyPath:@"status" context:kStatusContext];
            [self->_player removeObserver:self forKeyPath:@"timeControlStatus" context:kControlContext];
            self->_observing = NO;
        }
        NSNotificationCenter *center = [NSNotificationCenter defaultCenter];
        if (self->_endObserver) [center removeObserver:self->_endObserver];
        if (self->_failObserver) [center removeObserver:self->_failObserver];
        if (self->_errorLogObserver) [center removeObserver:self->_errorLogObserver];
        self->_endObserver = nil;
        self->_failObserver = nil;
        self->_errorLogObserver = nil;
        [self->_player pause];
        [self->_item cancelPendingSeeks];
        [self->_item.asset cancelLoading];
        if (self->_output) [self->_item removeOutput:self->_output];
        [self->_player replaceCurrentItemWithPlayerItem:nil];
        self->_player = nil;
        self->_item = nil;
        self->_output = nil;
        self->_target = nil;
        // The JVM's TextureViewSource holds its own reference to the surface.
        if (self->_surface) CFRelease(self->_surface);
        self->_surface = NULL;
        if (self->_textureCache) CFRelease(self->_textureCache);
        self->_textureCache = NULL;
        atomic_fetch_sub(&g_live, 1);
    });
}

@end

// ---- Commands --------------------------------------------------------------------------------

static void withSession(jlong sid, void (^block)(NMSession *s)) {
    NMSession *s = find(sid);
    if (!s) return;
    dispatch_async(s->_queue, ^{
        if (!s->_released && !s->_errored && s->_player) block(s);
    });
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    JNIEnv *e = NULL;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
    jclass local = (*e)->FindClass(e, "dev/nucleusframework/mediaplayer/macos/MacMediaBridge");
    if (!local) return JNI_ERR;
    g_bridge = (*e)->NewGlobalRef(e, local);
    (*e)->DeleteLocalRef(e, local);
    g_onReady = (*e)->GetStaticMethodID(e, g_bridge, "onReady", "(JJIIZZLjava/lang/String;JFII)V");
    g_onEvent = (*e)->GetStaticMethodID(e, g_bridge, "onEvent", "(JIJ)V");
    g_onError = (*e)->GetStaticMethodID(e, g_bridge, "onError", "(JILjava/lang/String;)V");
    g_onTexture = (*e)->GetStaticMethodID(e, g_bridge, "onTexture", "(JJII)V");
    g_onFrame = (*e)->GetStaticMethodID(e, g_bridge, "onFrame", "(J)V");
    if (!g_onReady || !g_onEvent || !g_onError || !g_onTexture || !g_onFrame) return JNI_ERR;
    pthread_key_create(&g_detachKey, detachThread);
    g_sessions = [NSMutableDictionary dictionary];
    return JNI_VERSION_1_8;
}

JNIEXPORT jboolean JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nOpen(JNIEnv *e, jclass cls,
                                                                                         jlong sid, jstring uri) {
    (void)cls;
    @autoreleasepool {
        NSString *source = fromJava(e, uri);
        NMSession *s = [[NMSession alloc] initWithId:sid];
        @synchronized(g_sessions) {
            g_sessions[@(sid)] = s;
        }
        TRACE("open session=%lld %s", (long long)sid, source.UTF8String);
        dispatch_async(s->_queue, ^{
            if (!s->_released) [s openURL:source];
        });
        return JNI_TRUE;
    }
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nPlay(JNIEnv *e, jclass cls,
                                                                                     jlong sid) {
    withSession(sid, ^(NMSession *s) { [s play]; });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nPause(JNIEnv *e, jclass cls,
                                                                                      jlong sid) {
    withSession(sid, ^(NMSession *s) { [s pause]; });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nSeek(JNIEnv *e, jclass cls,
                                                                                     jlong sid, jlong ms) {
    NMSession *s = find(sid);
    // The position reads the target from the call on, before the queue gets to it.
    if (s) atomic_store(&s->_positionMs, ms);
    withSession(sid, ^(NMSession *x) { [x seek:ms]; });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nSetVolume(JNIEnv *e, jclass cls,
                                                                                          jlong sid, jfloat volume) {
    withSession(sid, ^(NMSession *s) { s->_player.volume = volume; });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nSetRate(JNIEnv *e, jclass cls,
                                                                                        jlong sid, jfloat rate) {
    withSession(sid, ^(NMSession *s) { [s setRate:rate]; });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nSetLooping(JNIEnv *e, jclass cls,
                                                                                           jlong sid, jboolean on) {
    withSession(sid, ^(NMSession *s) { [s setLooping:on == JNI_TRUE]; });
}

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nPosition(JNIEnv *e, jclass cls,
                                                                                         jlong sid) {
    // The queue's cached value: a getter never waits on AVFoundation.
    NMSession *s = find(sid);
    return s ? atomic_load(&s->_positionMs) : 0;
}

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nDisplayedFrame(JNIEnv *e,
                                                                                               jclass cls, jlong sid) {
    NMSession *s = find(sid);
    return s ? atomic_load(&s->_presentedMs) : -1;
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nRelease(JNIEnv *e, jclass cls,
                                                                                        jlong sid) {
    NMSession *s = nil;
    @synchronized(g_sessions) {
        s = g_sessions[@(sid)];
        [g_sessions removeObjectForKey:@(sid)];
    }
    @autoreleasepool {
        [s releaseSession];
    }
}

JNIEXPORT jint JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nLiveSessions(JNIEnv *e,
                                                                                            jclass cls) {
    return atomic_load(&g_live);
}
