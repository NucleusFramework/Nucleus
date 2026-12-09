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
#import <CoreGraphics/CoreGraphics.h>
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

#include "audio_effects.h"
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

// How many samples a key-frame search walks each way (a GOP longer than that seeks exactly).
#define KEY_FRAME_SEARCH 1000

// ---- JNI ----------------------------------------------------------------------------------

static JavaVM *g_vm;
static jclass g_bridge;
static jmethodID g_onReady, g_onEvent, g_onError, g_onTexture, g_onFrame, g_onTracks, g_onCues, g_onMetadata;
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

// ---- Styled cues ---------------------------------------------------------------------------------

// The CMTextMarkup attributes of a legible output's cue, written in StyledCueCodec's format (see
// its KDoc): U+001F between fields, U+001E between spans, UTF-16 offsets. A cue with no style and
// no placement stays its plain text.

static NSString *cueColor(id value) {
    if (![value isKindOfClass:NSArray.class] || [value count] != 4) return @"";
    uint32_t argb = 0;
    for (id c in (NSArray *)value) {
        if (![c isKindOfClass:NSNumber.class]) return @"";
        double v = fmin(fmax([c doubleValue], 0.0), 1.0);
        argb = (argb << 8) | (uint32_t)lround(v * 255.0);
    }
    return [NSString stringWithFormat:@"%x", argb];
}

static BOOL cueFlag(id value) { return [value isKindOfClass:NSNumber.class] && [value boolValue]; }

// A percentage attribute as a fraction, or "" when absent.
static NSString *cueFraction(id value) {
    if (![value isKindOfClass:NSNumber.class]) return @"";
    return [NSString stringWithFormat:@"%g", [value doubleValue] / 100.0];
}

static NSString *cueAlignment(id value) {
    if (![value isKindOfClass:NSString.class]) return @"m";
    if ([value isEqualToString:(__bridge NSString *)kCMTextMarkupAlignmentType_Start] ||
        [value isEqualToString:(__bridge NSString *)kCMTextMarkupAlignmentType_Left])
        return @"s";
    if ([value isEqualToString:(__bridge NSString *)kCMTextMarkupAlignmentType_End] ||
        [value isEqualToString:(__bridge NSString *)kCMTextMarkupAlignmentType_Right])
        return @"e";
    return @"m";
}

// Returns nil for a cue with no visible text.
static NSString *encodeCue(NSAttributedString *s) {
    NSMutableString *raw = [s.string mutableCopy];
    // The codec's separators never reach the text; a space keeps the offsets.
    for (NSString *sep in @[ @"\x01", @"\x1f", @"\x1e" ]) {
        [raw replaceOccurrencesOfString:sep withString:@" " options:0 range:NSMakeRange(0, raw.length)];
    }
    NSCharacterSet *ws = NSCharacterSet.whitespaceAndNewlineCharacterSet;
    NSUInteger start = 0, end = raw.length;
    while (start < end && [ws characterIsMember:[raw characterAtIndex:start]]) start++;
    while (end > start && [ws characterIsMember:[raw characterAtIndex:end - 1]]) end--;
    if (start == end) return nil;
    NSString *text = [raw substringWithRange:NSMakeRange(start, end - start)];

    NSString *const kFg = (__bridge NSString *)kCMTextMarkupAttribute_ForegroundColorARGB;
    NSString *const kCharBg = (__bridge NSString *)kCMTextMarkupAttribute_CharacterBackgroundColorARGB;
    NSString *const kBg = (__bridge NSString *)kCMTextMarkupAttribute_BackgroundColorARGB;
    NSString *const kBold = (__bridge NSString *)kCMTextMarkupAttribute_BoldStyle;
    NSString *const kItalic = (__bridge NSString *)kCMTextMarkupAttribute_ItalicStyle;
    NSString *const kUnderline = (__bridge NSString *)kCMTextMarkupAttribute_UnderlineStyle;
    NSString *const kSize = (__bridge NSString *)kCMTextMarkupAttribute_RelativeFontSize;
    NSString *const kFont = (__bridge NSString *)kCMTextMarkupAttribute_FontFamilyName;
    NSString *const kLine = (__bridge NSString *)kCMTextMarkupAttribute_OrthogonalLinePositionPercentageRelativeToWritingDirection;
    NSString *const kPosition = (__bridge NSString *)kCMTextMarkupAttribute_TextPositionPercentageRelativeToWritingDirection;
    NSString *const kWidth = (__bridge NSString *)kCMTextMarkupAttribute_WritingDirectionSizePercentage;
    NSString *const kAlign = (__bridge NSString *)kCMTextMarkupAttribute_Alignment;

    // Placement applies to the whole cue: the first range that sets it wins.
    __block id line = nil, position = nil, width = nil, align = nil, window = nil;
    NSMutableArray<NSString *> *spans = [NSMutableArray array];
    [s enumerateAttributesInRange:NSMakeRange(0, s.length)
                          options:0
                       usingBlock:^(NSDictionary<NSAttributedStringKey, id> *attrs, NSRange range, BOOL *stop) {
                           if (!line) line = attrs[kLine];
                           if (!position) position = attrs[kPosition];
                           if (!width) width = attrs[kWidth];
                           if (!align) align = attrs[kAlign];
                           if (!window) window = attrs[kBg];
                           NSInteger from = MAX((NSInteger)range.location, (NSInteger)start) - (NSInteger)start;
                           NSInteger to = MIN((NSInteger)NSMaxRange(range), (NSInteger)end) - (NSInteger)start;
                           if (to <= from) return;
                           int flags = (cueFlag(attrs[kBold]) ? 1 : 0) | (cueFlag(attrs[kItalic]) ? 2 : 0) |
                                       (cueFlag(attrs[kUnderline]) ? 4 : 0);
                           NSString *color = cueColor(attrs[kFg]);
                           NSString *background = cueColor(attrs[kCharBg]);
                           id size = attrs[kSize];
                           NSString *relative = [size isKindOfClass:NSNumber.class] && [size doubleValue] > 0
                                                    ? [NSString stringWithFormat:@"%g", [size doubleValue] / 100.0]
                                                    : @"";
                           // A size of 100 % is the player's own size.
                           if ([relative isEqualToString:@"1"]) relative = @"";
                           id font = attrs[kFont];
                           NSString *family = [font isKindOfClass:NSString.class] ? font : @"";
                           if (!flags && !color.length && !background.length && !relative.length && !family.length) return;
                           [spans addObject:[NSString stringWithFormat:@"%ld,%ld,%d,%@,%@,%@,%@", (long)from, (long)to,
                                                                       flags, color, background, relative, family]];
                       }];
    NSString *windowColor = cueColor(window);
    NSString *alignment = cueAlignment(align);
    NSString *lineValue = cueFraction(line), *positionValue = cueFraction(position), *sizeValue = cueFraction(width);
    if (!spans.count && !lineValue.length && !positionValue.length && !sizeValue.length && !windowColor.length &&
        [alignment isEqualToString:@"m"])
        return text;
    // text, line, line type, line anchor, position, position anchor, size, alignment, window, spans
    return [@[
        text, lineValue, @"f", @"s", positionValue, @"m", sizeValue, alignment, windowColor,
        [spans componentsJoinedByString:@"\x1e"]
    ] componentsJoinedByString:@"\x1f"];
}

// ---- Sessions ------------------------------------------------------------------------------------

static void *kStatusContext = &kStatusContext;
static void *kLoadedRangesContext = &kLoadedRangesContext;
static void *kControlContext = &kControlContext;

@interface NMSession : NSObject <AVPlayerItemLegibleOutputPushDelegate, AVPlayerItemMetadataOutputPushDelegate>
@property(atomic, copy) NSArray<NSValue *> *bufferedTimeRanges;
- (instancetype)initWithId:(jlong)sid;
- (void)openURL:(NSString *)uri mimeType:(NSString *)mimeType;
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

    // Options and capabilities.
    BOOL _audioOnly;     // no video output, the item's video tracks disabled
    BOOL _closestSync;   // seeks land on the closest key frame
    BOOL _preservesPitch;
    BOOL _live;          // an unbounded stream: its seekable window is tracked
    AVAssetTrack *_videoTrack;
    AVAssetTrack *_audioTrack;

    // Stats and live window, written by the queue, read by any thread.
    atomic_llong _rendered;
    atomic_llong _dropped;
    atomic_llong _bufferedAhead;
    atomic_llong _seekableStart;  // -1 without a window
    atomic_llong _seekableEnd;
    CFTimeInterval _nextStatsAt;

    // Tracks: the options offered, in the order of their ids.
    NSArray *_variants;  // AVAssetVariant with video, "v:<i>"
    AVMediaSelectionGroup *_audioGroup;
    NSArray<AVMediaSelectionOption *> *_audioOptions;  // "a:<i>"
    AVMediaSelectionGroup *_textGroup;
    NSArray<AVMediaSelectionOption *> *_textOptions;  // "t:<i>"
    NSInteger _variant;                               // the variant asked for, -1 for adaptive
    NSString *_reportedTracks;
    NSString *_reportedCues;
    AVPlayerItemLegibleOutput *_legibleOutput;
    AVPlayerItemMetadataOutput *_metadataOutput;
    id _selectionObserver;

    // Audio effects: the tap is installed on the first effect asked for.
    AudioEffects *_effects;
    BOOL _effectsWanted;
    BOOL _effectsInstalled;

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
        atomic_store(&_seekableStart, -1);
        atomic_store(&_seekableEnd, -1);
        _preservesPitch = YES;
        _variant = -1;
        _effects = audioEffectsCreate();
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

- (void)openURL:(NSString *)uri mimeType:(NSString *)mimeType {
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
    if (!_audioOnly) {
        if (!ensureMetal()) {
            [self fail:ERR_UNKNOWN message:@"No Metal device"];
            return;
        }
        CVMetalTextureCacheCreate(kCFAllocatorDefault, nil, g_device, nil, &_textureCache);
    }

    // Precise timing: exact durations and frame-exact seeks on every container.
    NSMutableDictionary *options = [@{AVURLAssetPreferPreciseDurationAndTimingKey : @YES} mutableCopy];
    if (@available(macOS 14.0, *)) {
        if (mimeType) options[AVURLAssetOverrideMIMETypeKey] = mimeType;
    }
    AVURLAsset *asset = [AVURLAsset URLAssetWithURL:url options:options];
    _item = [AVPlayerItem playerItemWithAsset:asset];
    if (!_audioOnly) {
        _output = [[AVPlayerItemVideoOutput alloc] initWithPixelBufferAttributes:@{
            (id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
            (id)kCVPixelBufferMetalCompatibilityKey : @YES,
            (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
        }];
        [_item addOutput:_output];
    }
    // Timed ID3 of an HLS stream, delivered when playback reaches it.
    _metadataOutput = [[AVPlayerItemMetadataOutput alloc] initWithIdentifiers:nil];
    [_metadataOutput setDelegate:self queue:_queue];
    [_item addOutput:_metadataOutput];
    _item.audioTimePitchAlgorithm =
        _preservesPitch ? AVAudioTimePitchAlgorithmSpectral : AVAudioTimePitchAlgorithmVarispeed;
    _player = [AVPlayer playerWithPlayerItem:_item];
    _player.actionAtItemEnd = AVPlayerActionAtItemEndPause;  // looping is setLooping's
    _player.preventsDisplaySleepDuringVideoPlayback = NO;    // the app decides (energy-manager)
    // The stream's default audio and no subtitles, as on every platform: not the system's languages
    // (nor its machine-translated subtitles).
    _player.appliesMediaSelectionCriteriaAutomatically = NO;

    [_item addObserver:self forKeyPath:@"status" options:NSKeyValueObservingOptionInitial context:kStatusContext];
    [_item addObserver:self forKeyPath:@"loadedTimeRanges" options:NSKeyValueObservingOptionInitial context:kLoadedRangesContext];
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
    _selectionObserver = [center addObserverForName:AVPlayerItemMediaSelectionDidChangeNotification
                                             object:_item
                                              queue:nil
                                         usingBlock:^(NSNotification *note) {
                                             NMSession *s = weakSelf;
                                             if (s) dispatch_async(s->_queue, ^{ [s reportTracks]; });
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
    } else if (context == kLoadedRangesContext) {
        dispatch_async(_queue, ^{ self.bufferedTimeRanges = self->_item.loadedTimeRanges; });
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
        [asset loadValuesAsynchronouslyForKeys:@[
            @"tracks", @"duration", @"availableMediaCharacteristicsWithMediaSelectionOptions", @"variants"
        ]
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
    _live = CMTIME_IS_INDEFINITE(duration);
    _audioTrack = audios.firstObject;
    if (_audioOnly) {
        // The picture is never decoded: the item's video tracks are off.
        for (AVPlayerItemTrack *track in _item.tracks) {
            if ([track.assetTrack.mediaType isEqualToString:AVMediaTypeVideo]) track.enabled = NO;
        }
        videos = @[];
    }
    _videoTrack = videos.firstObject;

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
    [self prepareTracks];
    if (_effectsWanted) [self installEffects];
}

// ---- Tracks (queue) ----

// Options a user would choose: not the machine-translated subtitles the system adds.
static NSArray<AVMediaSelectionOption *> *offered(AVMediaSelectionGroup *group) {
    NSMutableArray *out = [NSMutableArray array];
    for (AVMediaSelectionOption *o in group.options) {
        if (![o hasMediaCharacteristic:@"public.machine-generated"]) [out addObject:o];
    }
    return out;
}

- (void)prepareTracks {
    AVAsset *asset = _item.asset;
    if (@available(macOS 12.0, *)) {
        if ([asset isKindOfClass:[AVURLAsset class]]) {
            NSMutableArray *variants = [NSMutableArray array];
            for (AVAssetVariant *v in ((AVURLAsset *)asset).variants) {
                if (v.videoAttributes && v.videoAttributes.presentationSize.width > 0) [variants addObject:v];
            }
            _variants = variants;
        }
    }
    _audioGroup = [asset mediaSelectionGroupForMediaCharacteristic:AVMediaCharacteristicAudible];
    _audioOptions = offered(_audioGroup);
    _textGroup = [asset mediaSelectionGroupForMediaCharacteristic:AVMediaCharacteristicLegible];
    _textOptions = offered(_textGroup);
    if (_audioGroup.defaultOption) [_item selectMediaOption:_audioGroup.defaultOption inMediaSelectionGroup:_audioGroup];
    if (_textGroup) {
        [_item selectMediaOption:nil inMediaSelectionGroup:_textGroup];
        _legibleOutput = [[AVPlayerItemLegibleOutput alloc] init];
        // Our cues are drawn by the surface; the player draws none.
        _legibleOutput.suppressesPlayerRendering = YES;
        // Styles from the file only: the player's own subtitle style stands for the user's.
        _legibleOutput.textStylingResolution = AVPlayerItemLegibleOutputTextStylingResolutionSourceAndRulesOnly;
        [_legibleOutput setDelegate:self queue:_queue];
        [_item addOutput:_legibleOutput];
    }
    [self reportTracks];
}

static NSString *field(NSString *s) {
    if (!s) return @"";
    return [[s stringByReplacingOccurrencesOfString:@"\t" withString:@" "]
        stringByReplacingOccurrencesOfString:@"\n"
                                  withString:@" "];
}

- (void)reportTracks {
    if (_released || _errored || !_ready) return;
    NSMutableString *out = [NSMutableString string];
    // Video: the stream's variants (the one on screen selected while adaptive), or the file's track.
    if (!_audioOnly) {
        if (_variants.count > 0) {
            if (@available(macOS 12.0, *)) {
                [_variants enumerateObjectsUsingBlock:^(AVAssetVariant *v, NSUInteger i, BOOL *stop) {
                    const CGSize size = v.videoAttributes.presentationSize;
                    const int w = (int)llround(size.width), h = (int)llround(size.height);
                    const BOOL selected = self->_variant >= 0
                                              ? (NSInteger)i == self->_variant
                                              : (w == self->_displayWidth && h == self->_displayHeight);
                    [out appendFormat:@"v:%lu\t\t\t%d\t%d\t%lld\t%d\n", (unsigned long)i, w, h,
                                      (long long)v.peakBitRate, selected];
                }];
            }
        } else if (_videoTrack) {
            [out appendFormat:@"v:0\t\t%@\t%d\t%d\t%lld\t1\n", field(_videoTrack.extendedLanguageTag), _displayWidth,
                              _displayHeight, (long long)_videoTrack.estimatedDataRate];
        }
    }
    AVMediaSelection *selection = _item.currentMediaSelection;
    if (_audioOptions.count > 0) {
        AVMediaSelectionOption *chosen = [selection selectedMediaOptionInMediaSelectionGroup:_audioGroup];
        [_audioOptions enumerateObjectsUsingBlock:^(AVMediaSelectionOption *o, NSUInteger i, BOOL *stop) {
            [out appendFormat:@"a:%lu\t%@\t%@\t0\t0\t0\t%d\n", (unsigned long)i, field(o.displayName),
                              field(o.extendedLanguageTag), [o isEqual:chosen]];
        }];
    } else if (_audioTrack) {
        [out appendFormat:@"a:0\t\t%@\t0\t0\t%lld\t1\n", field(_audioTrack.extendedLanguageTag),
                          (long long)_audioTrack.estimatedDataRate];
    }
    if (_textOptions.count > 0) {
        AVMediaSelectionOption *chosen = [selection selectedMediaOptionInMediaSelectionGroup:_textGroup];
        [_textOptions enumerateObjectsUsingBlock:^(AVMediaSelectionOption *o, NSUInteger i, BOOL *stop) {
            [out appendFormat:@"t:%lu\t%@\t%@\t0\t0\t0\t%d\n", (unsigned long)i, field(o.displayName),
                              field(o.extendedLanguageTag), [o isEqual:chosen]];
        }];
    }
    if ([out isEqualToString:_reportedTracks ?: @""] && _reportedTracks) return;
    _reportedTracks = [out copy];
    JNIEnv *e = env();
    if (!e) return;
    jstring j = utf16(e, out);
    (*e)->CallStaticVoidMethod(e, g_bridge, g_onTracks, _sid, j);
    nucleus_jni_clear_exception(e);
    if (j) (*e)->DeleteLocalRef(e, j);
}

- (void)selectTrack:(NSString *)trackId {
    const NSInteger index = [trackId substringFromIndex:2].integerValue;
    if ([trackId hasPrefix:@"v:"]) {
        if (index < 0 || index >= (NSInteger)_variants.count) return;
        if (@available(macOS 12.0, *)) {
            AVAssetVariant *v = _variants[index];
            _variant = index;
            // AVPlayer only lets an app cap its adaptation: at this variant's size and bit rate.
            _item.preferredMaximumResolution = v.videoAttributes.presentationSize;
            _item.preferredPeakBitRate = v.peakBitRate;
        }
    } else if ([trackId hasPrefix:@"a:"]) {
        if (index < 0 || index >= (NSInteger)_audioOptions.count) return;
        [_item selectMediaOption:_audioOptions[index] inMediaSelectionGroup:_audioGroup];
    } else if ([trackId hasPrefix:@"t:"]) {
        if (index < 0 || index >= (NSInteger)_textOptions.count) return;
        [_item selectMediaOption:_textOptions[index] inMediaSelectionGroup:_textGroup];
        [self refreshCues];
    }
    [self reportTracks];
}

- (void)clearTrackSelection:(int)type {
    switch (type) {
    case 0:
        if (_audioGroup.defaultOption) [_item selectMediaOption:_audioGroup.defaultOption inMediaSelectionGroup:_audioGroup];
        break;
    case 1:
        _variant = -1;
        _item.preferredMaximumResolution = CGSizeZero;
        _item.preferredPeakBitRate = 0;
        break;
    default:
        if (_textGroup) [_item selectMediaOption:nil inMediaSelectionGroup:_textGroup];
        [self reportCues:@[]];
        break;
    }
    [self reportTracks];
}

// A legible output delivers a cue once: after a seek back into one it already delivered, it says
// nothing. A new output delivers the cues at the current time again.
- (void)refreshCues {
    if (!_legibleOutput || ![_item.currentMediaSelection selectedMediaOptionInMediaSelectionGroup:_textGroup]) return;
    [_legibleOutput setDelegate:nil queue:nil];
    [_item removeOutput:_legibleOutput];
    _legibleOutput = [[AVPlayerItemLegibleOutput alloc] init];
    _legibleOutput.suppressesPlayerRendering = YES;
    _legibleOutput.textStylingResolution = AVPlayerItemLegibleOutputTextStylingResolutionSourceAndRulesOnly;
    [_legibleOutput setDelegate:self queue:_queue];
    [_item addOutput:_legibleOutput];
}

- (void)reportCues:(NSArray<NSString *> *)cues {
    NSString *joined = [cues componentsJoinedByString:@"\x01"];
    if ([joined isEqualToString:_reportedCues ?: @""] && _reportedCues) return;
    _reportedCues = joined;
    JNIEnv *e = env();
    if (!e) return;
    jstring j = utf16(e, joined);
    (*e)->CallStaticVoidMethod(e, g_bridge, g_onCues, _sid, j);
    nucleus_jni_clear_exception(e);
    if (j) (*e)->DeleteLocalRef(e, j);
}

// AVPlayerItemLegibleOutputPushDelegate, on the queue: the cues showing now (none between cues).
- (void)legibleOutput:(AVPlayerItemLegibleOutput *)output
    didOutputAttributedStrings:(NSArray<NSAttributedString *> *)strings
            nativeSampleBuffers:(NSArray *)nativeSamples
                    forItemTime:(CMTime)itemTime {
    if (_released || _errored) return;
    if (![_item.currentMediaSelection selectedMediaOptionInMediaSelectionGroup:_textGroup]) {
        [self reportCues:@[]];
        return;
    }
    NSMutableArray<NSString *> *cues = [NSMutableArray array];
    for (NSAttributedString *s in strings) {
        NSString *cue = encodeCue(s);
        if (cue) [cues addObject:cue];
    }
    [self reportCues:cues];
}

// AVPlayerItemMetadataOutputPushDelegate, on the queue: timed ID3 frames as playback reaches them.
- (void)metadataOutput:(AVPlayerItemMetadataOutput *)output
    didOutputTimedMetadataGroups:(NSArray<AVTimedMetadataGroup *> *)groups
             fromPlayerItemTrack:(AVPlayerItemTrack *)track {
    if (_released || _errored) return;
    JNIEnv *e = env();
    if (!e) return;
    for (AVTimedMetadataGroup *group in groups) {
        const long long at = millisDown(group.timeRange.start);
        for (AVMetadataItem *item in group.items) {
            NSString *identifier = item.identifier;
            // ID3 frames only ("id3/TXXX"): the other key spaces carry no event of the stream.
            if (![identifier hasPrefix:@"id3/"]) continue;
            NSString *value = [identifier substringFromIndex:4];
            NSString *info = item.extraAttributes[AVMetadataExtraAttributeInfoKey];
            NSString *data = item.stringValue ?: @"";
            TRACE("metadata %s %s at %lldms session=%lld", value.UTF8String, data.UTF8String, at, (long long)_sid);
            jstring jv = utf16(e, value), ji = utf16(e, [info isKindOfClass:NSString.class] ? info : @""),
                    jd = utf16(e, data);
            (*e)->CallStaticVoidMethod(e, g_bridge, g_onMetadata, _sid, jv, ji, jd, (jlong)at);
            nucleus_jni_clear_exception(e);
            if (jv) (*e)->DeleteLocalRef(e, jv);
            if (ji) (*e)->DeleteLocalRef(e, ji);
            if (jd) (*e)->DeleteLocalRef(e, jd);
        }
    }
}

// ---- Audio effects (queue) ----

// The tap on the audio track, once: AVFoundation applies an audio mix to file-based assets only.
- (void)installEffects {
    if (_effectsInstalled || !_audioTrack || _audioOptions.count > 0 || _variants.count > 0) return;
    AVAudioMix *mix = audioEffectsMix(_effects, _audioTrack);
    if (!mix) return;
    _item.audioMix = mix;
    _effectsInstalled = YES;
}

// ---- Stats and live window (queue) ----

#define STATS_INTERVAL_S 0.1

- (void)updateStats:(CMTime)now {
    const CFTimeInterval t = CACurrentMediaTime();
    if (t < _nextStatsAt) return;
    _nextStatsAt = t + STATS_INTERVAL_S;
    if (!CMTIME_IS_NUMERIC(now)) return;
    // Buffered ahead: the loaded range holding the position.
    long long ahead = 0;
    for (NSValue *v in _item.loadedTimeRanges) {
        const CMTimeRange r = v.CMTimeRangeValue;
        if (CMTimeRangeContainsTime(r, now) || CMTimeCompare(CMTimeRangeGetEnd(r), now) == 0) {
            ahead = millisDown(CMTimeSubtract(CMTimeRangeGetEnd(r), now));
        }
    }
    atomic_store(&_bufferedAhead, ahead);
    long long dropped = 0;
    for (AVPlayerItemAccessLogEvent *event in _item.accessLog.events) {
        if (event.numberOfDroppedVideoFrames > 0) dropped += event.numberOfDroppedVideoFrames;
    }
    atomic_store(&_dropped, dropped);
    if (_live) {
        // The DVR window: from the first seekable range's start to the last one's end. AVPlayer's
        // seekable ranges stop three target durations before the live edge, yet it seeks exactly
        // into what it has loaded past them: the window reaches the end of that too.
        NSArray<NSValue *> *ranges = _item.seekableTimeRanges;
        if (ranges.count > 0) {
            const CMTimeRange first = ranges.firstObject.CMTimeRangeValue, last = ranges.lastObject.CMTimeRangeValue;
            long long end = millisDown(CMTimeRangeGetEnd(last));
            for (NSValue *v in _item.loadedTimeRanges) end = MAX(end, millisDown(CMTimeRangeGetEnd(v.CMTimeRangeValue)));
            atomic_store(&_seekableStart, millisUp(first.start));
            atomic_store(&_seekableEnd, end);
        }
    }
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
    [self updateStats:now];
    if (!_output) return;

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
    atomic_fetch_add(&_rendered, 1);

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

// The key frame closest to [target] on the video track, or invalid when the track cannot tell
// (an HLS stream). AVFoundation lands exactly on any target, whatever the tolerance.
- (CMTime)closestKeyFrame:(CMTime)target {
    AVAssetTrack *track = _videoTrack;
    if (!track || !track.canProvideSampleCursors) return kCMTimeInvalid;
    AVSampleCursor *at = [track makeSampleCursorWithPresentationTimeStamp:target];
    if (!at) return kCMTimeInvalid;
    CMTime before = kCMTimeInvalid, after = kCMTimeInvalid;
    AVSampleCursor *c = [at copy];
    for (int i = 0; i < KEY_FRAME_SEARCH; i++) {
        if (c.currentSampleSyncInfo.sampleIsFullSync) {
            before = c.presentationTimeStamp;
            break;
        }
        if ([c stepInDecodeOrderByCount:-1] != -1) break;
    }
    c = [at copy];
    for (int i = 0; i < KEY_FRAME_SEARCH; i++) {
        if ([c stepInDecodeOrderByCount:1] != 1) break;
        if (c.currentSampleSyncInfo.sampleIsFullSync) {
            after = c.presentationTimeStamp;
            break;
        }
    }
    if (!CMTIME_IS_NUMERIC(after)) return before;
    if (!CMTIME_IS_NUMERIC(before)) return after;
    const double t = CMTimeGetSeconds(target);
    return t - CMTimeGetSeconds(before) <= CMTimeGetSeconds(after) - t ? before : after;
}

- (void)seek:(long long)ms {
    [self wake];
    const NSUInteger token = ++_seekToken;
    if (_closestSync) {
        const CMTime key = [self closestKeyFrame:CMTimeMake(ms, 1000)];
        // The key frame's own time, to the millisecond: that is the position once landed.
        if (CMTIME_IS_NUMERIC(key)) ms = CMTimeConvertScale(key, 1000, kCMTimeRoundingMethod_RoundHalfAwayFromZero).value;
    }
    atomic_store(&_positionMs, ms);
    // Zero tolerance: the frame containing the target (or the key frame chosen above).
    [_player seekToTime:CMTimeMake(ms, 1000)
          toleranceBefore:kCMTimeZero
           toleranceAfter:kCMTimeZero
        completionHandler:^(BOOL finished) {
            // A newer seek cancels this one (finished = NO): only the latest is answered.
            if (!finished) return;
            dispatch_async(self->_queue, ^{
                if (token == self->_seekToken && !self->_released) {
                    [self refreshCues];
                    [self event:EV_SEEKED value:ms];
                }
            });
        }];
}

- (void)setRate:(float)rate {
    _rate = rate;
    // Setting the rate of a paused AVPlayer starts it: only applied now while playing.
    if (_playing) _player.rate = rate;
}

- (void)setPreservesPitch:(BOOL)preserves {
    _preservesPitch = preserves;
    _item.audioTimePitchAlgorithm =
        preserves ? AVAudioTimePitchAlgorithmSpectral : AVAudioTimePitchAlgorithmVarispeed;
}

- (void)setLooping:(BOOL)looping {
    _looping = looping;
    _player.actionAtItemEnd = looping ? AVPlayerActionAtItemEndNone : AVPlayerActionAtItemEndPause;
}

- (void)dealloc {
    audioEffectsRelease(_effects);
}

// ---- Release (any thread but the queue) ----

- (void)releaseSession {
    dispatch_sync(_queue, ^{
        if (self->_released) return;
        self->_released = YES;
        [self stopTimer];
        if (self->_observing) {
            [self->_item removeObserver:self forKeyPath:@"loadedTimeRanges" context:kLoadedRangesContext];
            [self->_item removeObserver:self forKeyPath:@"status" context:kStatusContext];
            [self->_player removeObserver:self forKeyPath:@"timeControlStatus" context:kControlContext];
            self->_observing = NO;
        }
        NSNotificationCenter *center = [NSNotificationCenter defaultCenter];
        if (self->_endObserver) [center removeObserver:self->_endObserver];
        if (self->_failObserver) [center removeObserver:self->_failObserver];
        if (self->_errorLogObserver) [center removeObserver:self->_errorLogObserver];
        if (self->_selectionObserver) [center removeObserver:self->_selectionObserver];
        self->_selectionObserver = nil;
        [self->_legibleOutput setDelegate:nil queue:nil];
        [self->_metadataOutput setDelegate:nil queue:nil];
        self->_item.audioMix = nil;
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
    g_onTracks = (*e)->GetStaticMethodID(e, g_bridge, "onTracks", "(JLjava/lang/String;)V");
    g_onCues = (*e)->GetStaticMethodID(e, g_bridge, "onCues", "(JLjava/lang/String;)V");
    g_onMetadata = (*e)->GetStaticMethodID(e, g_bridge, "onMetadata",
                                           "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;J)V");
    if (!g_onReady || !g_onEvent || !g_onError || !g_onTexture || !g_onFrame || !g_onTracks || !g_onCues ||
        !g_onMetadata) {
        return JNI_ERR;
    }
    pthread_key_create(&g_detachKey, detachThread);
    g_sessions = [NSMutableDictionary dictionary];
    return JNI_VERSION_1_8;
}

static jboolean openSession(JNIEnv *e, jlong sid, jstring uri, jboolean audioOnly, NSString *mimeType) {
    @autoreleasepool {
        NSString *source = fromJava(e, uri);
        NMSession *s = [[NMSession alloc] initWithId:sid];
        s->_audioOnly = audioOnly == JNI_TRUE;
        @synchronized(g_sessions) {
            g_sessions[@(sid)] = s;
        }
        TRACE("open session=%lld %s", (long long)sid, source.UTF8String);
        dispatch_async(s->_queue, ^{
            if (!s->_released) [s openURL:source mimeType:mimeType];
        });
        return JNI_TRUE;
    }
}

JNIEXPORT jboolean JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nOpen(
    JNIEnv *e, jclass cls, jlong sid, jstring uri, jboolean audioOnly) {
    return openSession(e, sid, uri, audioOnly, nil);
}

JNIEXPORT jboolean JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nOpenWithMimeType(
    JNIEnv *e, jclass cls, jlong sid, jstring uri, jboolean audioOnly, jstring mimeType) {
    @autoreleasepool {
        return openSession(e, sid, uri, audioOnly, fromJava(e, mimeType));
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

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nSetSeekMode(JNIEnv *e, jclass cls,
                                                                                            jlong sid,
                                                                                            jboolean closestSync) {
    withSession(sid, ^(NMSession *s) { s->_closestSync = closestSync == JNI_TRUE; });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nSetPreservesPitch(
    JNIEnv *e, jclass cls, jlong sid, jboolean preserves) {
    withSession(sid, ^(NMSession *s) { [s setPreservesPitch:preserves == JNI_TRUE]; });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nSetAudioEffects(
    JNIEnv *e, jclass cls, jlong sid, jfloat gainDb, jfloatArray hz, jfloatArray db) {
    const jsize n = MIN((*e)->GetArrayLength(e, hz), EFFECT_MAX_BANDS);
    float bandHz[EFFECT_MAX_BANDS], bandDb[EFFECT_MAX_BANDS];
    (*e)->GetFloatArrayRegion(e, hz, 0, n, bandHz);
    (*e)->GetFloatArrayRegion(e, db, 0, n, bandDb);
    NMSession *s = find(sid);
    if (!s) return;
    // Taken by the tap from its next buffer on, wherever the queue is.
    audioEffectsSet(s->_effects, gainDb, n, bandHz, bandDb);
    withSession(sid, ^(NMSession *x) {
        x->_effectsWanted = YES;
        if (x->_ready) [x installEffects];
    });
}

JNIEXPORT jfloat JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nOutputLevel(JNIEnv *e, jclass cls,
                                                                                            jlong sid) {
    NMSession *s = find(sid);
    return s && s->_effectsInstalled ? audioEffectsLevel(s->_effects) : NAN;
}

JNIEXPORT jdoubleArray JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nBufferedRanges(
    JNIEnv *e, jclass cls, jlong sid) {
    @autoreleasepool {
        NMSession *s = find(sid);
        if (!s) return NULL;
        NSArray<NSValue *> *ranges = s.bufferedTimeRanges;
        if (ranges.count > INT32_MAX / 2) return NULL;
        jdoubleArray out = (*e)->NewDoubleArray(e, (jsize)ranges.count * 2);
        if (!out || !ranges.count) return out;
        jdouble *pairs = (*e)->GetDoubleArrayElements(e, out, NULL);
        if (!pairs) return NULL;
        NSUInteger i = 0;
        for (NSValue *value in ranges) {
            CMTimeRange range = value.CMTimeRangeValue;
            pairs[i++] = CMTimeGetSeconds(range.start);
            pairs[i++] = CMTimeGetSeconds(CMTimeRangeGetEnd(range));
        }
        (*e)->ReleaseDoubleArrayElements(e, out, pairs, 0);
        return out;
    }
}

JNIEXPORT jlongArray JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nStats(JNIEnv *e, jclass cls,
                                                                                          jlong sid) {
    NMSession *s = find(sid);
    if (!s) return NULL;
    const jlong values[3] = {atomic_load(&s->_rendered), atomic_load(&s->_dropped), atomic_load(&s->_bufferedAhead)};
    jlongArray out = (*e)->NewLongArray(e, 3);
    if (out) (*e)->SetLongArrayRegion(e, out, 0, 3, values);
    return out;
}

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nSeekableStart(JNIEnv *e,
                                                                                             jclass cls, jlong sid) {
    NMSession *s = find(sid);
    return s ? atomic_load(&s->_seekableStart) : -1;
}

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nSeekableEnd(JNIEnv *e, jclass cls,
                                                                                           jlong sid) {
    NMSession *s = find(sid);
    return s ? atomic_load(&s->_seekableEnd) : -1;
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nSelectTrack(JNIEnv *e, jclass cls,
                                                                                          jlong sid, jstring trackId) {
    NSString *t = fromJava(e, trackId);
    withSession(sid, ^(NMSession *s) { [s selectTrack:t]; });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nClearTrackSelection(
    JNIEnv *e, jclass cls, jlong sid, jint type) {
    withSession(sid, ^(NMSession *s) { [s clearTrackSelection:type]; });
}

// The frame of [uri] containing [ms], decoded apart from any session: {width, height, ARGB...}, or
// null. Blocking (the caller is off the main thread).
JNIEXPORT jintArray JNICALL Java_dev_nucleusframework_mediaplayer_macos_MacMediaBridge_nThumbnail(JNIEnv *e, jclass cls,
                                                                                             jstring uri, jlong ms) {
    @autoreleasepool {
        NSString *source = fromJava(e, uri);
        NSURL *url = [source hasPrefix:@"/"] ? [NSURL fileURLWithPath:source] : [NSURL URLWithString:source];
        if (!url) return NULL;
        AVURLAsset *asset = [AVURLAsset URLAssetWithURL:url options:@{AVURLAssetPreferPreciseDurationAndTimingKey : @YES}];
        AVAssetImageGenerator *generator = [AVAssetImageGenerator assetImageGeneratorWithAsset:asset];
        generator.appliesPreferredTrackTransform = YES;
        // The frame containing the time, not the nearest key frame.
        generator.requestedTimeToleranceBefore = kCMTimeZero;
        generator.requestedTimeToleranceAfter = kCMTimeZero;
        __block CGImageRef image = NULL;
        dispatch_semaphore_t done = dispatch_semaphore_create(0);
        [generator generateCGImagesAsynchronouslyForTimes:@[ [NSValue valueWithCMTime:CMTimeMake(ms, 1000)] ]
                                        completionHandler:^(CMTime requested, CGImageRef cg, CMTime actual,
                                                            AVAssetImageGeneratorResult result, NSError *error) {
                                            if (result == AVAssetImageGeneratorSucceeded && cg) image = CGImageRetain(cg);
                                            if (error) TRACE("thumbnail: %s", error.localizedDescription.UTF8String);
                                            dispatch_semaphore_signal(done);
                                        }];
        dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER);
        if (!image) return NULL;
        const size_t w = CGImageGetWidth(image), h = CGImageGetHeight(image);
        // 0xAARRGGBB ints: BGRA bytes in memory, little-endian.
        jint *pixels = malloc(w * h * sizeof(jint));
        CGColorSpaceRef space = CGColorSpaceCreateDeviceRGB();
        CGContextRef context = CGBitmapContextCreate(pixels, w, h, 8, w * 4, space,
                                                     kCGImageAlphaNoneSkipFirst | kCGBitmapByteOrder32Little);
        CGColorSpaceRelease(space);
        jintArray out = NULL;
        if (context) {
            CGContextDrawImage(context, CGRectMake(0, 0, w, h), image);
            CGContextRelease(context);
            out = (*e)->NewIntArray(e, (jsize)(2 + w * h));
            if (out) {
                const jint size[2] = {(jint)w, (jint)h};
                (*e)->SetIntArrayRegion(e, out, 0, 2, size);
                (*e)->SetIntArrayRegion(e, out, 2, (jsize)(w * h), pixels);
            }
        }
        free(pixels);
        CGImageRelease(image);
        return out;
    }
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
