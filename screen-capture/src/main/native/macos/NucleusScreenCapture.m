// macOS backend of the screen-capture module.
//
// macOS 14+: ScreenCaptureKit (SCScreenshotManager). Earlier: Core Graphics display and window
// images, resolved with dlsym because the macOS 15 SDK marks them obsoleted.
//
// Pixels leave as jint 0xAARRGGBB: a CGBitmapContext with kCGImageAlphaPremultipliedFirst |
// kCGBitmapByteOrder32Little stores B, G, R, A bytes, which is that int on little-endian.

#import <Foundation/Foundation.h>
#import <CoreGraphics/CoreGraphics.h>
#import <CoreVideo/CoreVideo.h>
#import <ScreenCaptureKit/ScreenCaptureKit.h>
#include <dlfcn.h>
#include <math.h>
#include <jni.h>
#include "../jni/nucleus_screen_capture_jni.h"
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include "../../../../../native-common/nucleus_jni.h"

#define STATUS_OK 0
#define STATUS_UNSUPPORTED 1
#define STATUS_PERMISSION_DENIED 2
#define STATUS_DISPLAY_NOT_FOUND 3
#define STATUS_WINDOW_NOT_FOUND 4
#define STATUS_FAILED 6
#define STATUS_TIMEOUT 7
#define STATUS_INVALID_REGION 8

#define PERMISSION_GRANTED 0
#define PERMISSION_DENIED 1
#define PERMISSION_NOT_DETERMINED 2

#define BACKEND_NONE 0
#define BACKEND_SCREEN_CAPTURE_KIT 2
#define BACKEND_CORE_GRAPHICS 3

#define MAX_DISPLAYS 32
#define CAPTURE_TIMEOUT_SECONDS 10.0

// SCStreamErrorUserDeclined, spelled out so the file also builds where the enum is missing.
#define SC_ERROR_USER_DECLINED (-3801)

typedef CGImageRef (*CreateDisplayImageForRectFn)(CGDirectDisplayID, CGRect);
typedef CGImageRef (*CreateWindowListImageFn)(CGRect, CGWindowListOption, CGWindowID, CGWindowImageOption);

static CreateDisplayImageForRectFn cgCreateDisplayImageForRect(void) {
    static CreateDisplayImageForRectFn fn;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        fn = (CreateDisplayImageForRectFn)dlsym(RTLD_DEFAULT, "CGDisplayCreateImageForRect");
    });
    return fn;
}

static CreateWindowListImageFn cgCreateWindowListImage(void) {
    static CreateWindowListImageFn fn;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        fn = (CreateWindowListImageFn)dlsym(RTLD_DEFAULT, "CGWindowListCreateImage");
    });
    return fn;
}

static BOOL hasScreenCaptureKit(void) {
    if (@available(macOS 14.0, *)) {
        return [SCScreenshotManager class] != nil;
    }
    return NO;
}

// ---------------------------------------------------------------------------------------------
// JNI result helpers
// ---------------------------------------------------------------------------------------------

static void setResult(JNIEnv *env, jintArray result, jint status, jint width, jint height) {
    if (result == NULL || (*env)->GetArrayLength(env, result) < 3) return;
    jint values[3] = {status, width, height};
    (*env)->SetIntArrayRegion(env, result, 0, 3, values);
}

// Reports the captured source's scale (px per point), in the result's fourth slot.
static void setScale(JNIEnv *env, jintArray result, CGFloat scale) {
    if (result == NULL || (*env)->GetArrayLength(env, result) < 4 || !(scale > 0)) return;
    jint value = (jint)lround(scale * 1000);
    (*env)->SetIntArrayRegion(env, result, 3, 1, &value);
}

static void setMessage(JNIEnv *env, jobjectArray message, NSString *text) {
    if (message == NULL || text == nil || (*env)->GetArrayLength(env, message) < 1) return;
    jstring str = (*env)->NewStringUTF(env, text.UTF8String ?: "");
    if (str == NULL) {
        nucleus_jni_clear_exception(env);
        return;
    }
    (*env)->SetObjectArrayElement(env, message, 0, str);
    (*env)->DeleteLocalRef(env, str);
}

static jintArray fail(JNIEnv *env, jintArray result, jobjectArray message, jint status, NSString *text) {
    setResult(env, result, status, 0, 0);
    setMessage(env, message, text);
    return NULL;
}

// Draws [image] into an opaque BGRA buffer and hands it to Java as 0xAARRGGBB ints.
static jintArray imageToPixels(JNIEnv *env, CGImageRef image, jintArray result, jobjectArray message) {
    size_t width = CGImageGetWidth(image);
    size_t height = CGImageGetHeight(image);
    if (width == 0 || height == 0 || (uint64_t)width * height > (uint64_t)INT32_MAX - 8) {
        return fail(env, result, message, STATUS_FAILED, [NSString stringWithFormat:@"Unusable image size %zux%zu", width, height]);
    }
    size_t count = width * height;
    uint32_t *buffer = calloc(count, sizeof(uint32_t));
    if (buffer == NULL) {
        return fail(env, result, message, STATUS_FAILED, @"Out of memory");
    }
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGContextRef context = CGBitmapContextCreate(
        buffer, width, height, 8, width * 4, space,
        (CGBitmapInfo)kCGImageAlphaPremultipliedFirst | kCGBitmapByteOrder32Little);
    CGColorSpaceRelease(space);
    if (context == NULL) {
        free(buffer);
        return fail(env, result, message, STATUS_FAILED, @"CGBitmapContextCreate failed");
    }
    CGContextSetBlendMode(context, kCGBlendModeCopy);
    CGContextDrawImage(context, CGRectMake(0, 0, (CGFloat)width, (CGFloat)height), image);
    CGContextRelease(context);
    for (size_t i = 0; i < count; i++) buffer[i] |= 0xFF000000u;

    jintArray pixels = (*env)->NewIntArray(env, (jsize)count);
    if (pixels == NULL) {
        free(buffer);
        nucleus_jni_clear_exception(env);
        return fail(env, result, message, STATUS_FAILED, @"Cannot allocate the pixel array");
    }
    (*env)->SetIntArrayRegion(env, pixels, 0, (jsize)count, (const jint *)buffer);
    free(buffer);
    setResult(env, result, STATUS_OK, (jint)width, (jint)height);
    return pixels;
}

// A region is captured from a grid-aligned rect around it and cropped back out:
// - a region starting mid-point (an odd pixel at 2x) is otherwise resampled;
// - the WindowServer re-renders the rect it is asked for, and dithered content (a gradient
//   wallpaper) follows a 32 px tile anchored at that rect: an unaligned origin gives pixels up
//   to 2 levels off the full capture's.
// ponytail: fixed 32 pt grid (>= 32 px at every scale), measured on macOS 26 at 2x; widen it if
// a display shows a larger dither tile.
#define CAPTURE_GRID_POINTS 32.0

static CGRect pointRectAround(CGRect regionPx, CGFloat scale) {
    CGFloat left = floor(regionPx.origin.x / scale / CAPTURE_GRID_POINTS) * CAPTURE_GRID_POINTS;
    CGFloat top = floor(regionPx.origin.y / scale / CAPTURE_GRID_POINTS) * CAPTURE_GRID_POINTS;
    CGFloat right = ceil(CGRectGetMaxX(regionPx) / scale);
    CGFloat bottom = ceil(CGRectGetMaxY(regionPx) / scale);
    return CGRectMake(left, top, right - left, bottom - top);
}

// +1 image: the [regionPx] pixels of [image], a capture of [points]. Consumes [image].
static CGImageRef cropToRegion(CGImageRef image, CGRect points, CGRect regionPx, CGFloat scale) {
    CGRect crop = CGRectMake(regionPx.origin.x - lround(points.origin.x * scale),
                             regionPx.origin.y - lround(points.origin.y * scale),
                             regionPx.size.width, regionPx.size.height);
    if (crop.origin.x == 0 && crop.origin.y == 0 &&
        CGImageGetWidth(image) == (size_t)crop.size.width && CGImageGetHeight(image) == (size_t)crop.size.height) {
        return image;
    }
    CGImageRef cropped = CGImageCreateWithImageInRect(image, crop);
    CGImageRelease(image);
    return cropped;
}

// ---------------------------------------------------------------------------------------------
// ScreenCaptureKit plumbing
// ---------------------------------------------------------------------------------------------

// Shared between a waiting caller and a completion handler that may outlive it (timeout).
@interface NucleusCaptureBox : NSObject
@property(nonatomic) BOOL done;
@property(nonatomic) BOOL abandoned;
@property(nonatomic, strong) NSError *error;
@property(nonatomic, strong) id value;
@property(nonatomic) CGImageRef image;
@end

@implementation NucleusCaptureBox
- (void)dealloc {
    if (_image != NULL) CGImageRelease(_image);
}
@end

// Waits for [sem]. ScreenCaptureKit completes on its own queue, so a plain wait is safe on any
// thread — including the main thread, whose run loop is deliberately not pumped here: turning
// it would dispatch the app's own events re-entrantly from inside a capture call.
static BOOL waitFor(dispatch_semaphore_t sem) {
    return dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, (int64_t)(CAPTURE_TIMEOUT_SECONDS * NSEC_PER_SEC))) == 0;
}

static BOOL isPermissionError(NSError *error) {
    return error != nil && error.code == SC_ERROR_USER_DECLINED;
}

// Fetches the shareable content; returns a status and fills [out] on success.
API_AVAILABLE(macos(14.0))
static jint shareableContent(BOOL onScreenOnly, SCShareableContent **out, NSString **why) {
    // Without the permission ScreenCaptureKit may never call back (seen on macOS 27), which
    // would surface as a Timeout after CAPTURE_TIMEOUT_SECONDS instead of PermissionDenied.
    if (!CGPreflightScreenCaptureAccess()) {
        *why = @"Screen recording permission is not granted";
        return STATUS_PERMISSION_DENIED;
    }
    NucleusCaptureBox *box = [NucleusCaptureBox new];
    dispatch_semaphore_t sem = dispatch_semaphore_create(0);
    [SCShareableContent getShareableContentExcludingDesktopWindows:NO
                                               onScreenWindowsOnly:onScreenOnly
                                                 completionHandler:^(SCShareableContent *content, NSError *error) {
        @synchronized(box) {
            box.value = content;
            box.error = error;
            box.done = YES;
        }
        dispatch_semaphore_signal(sem);
    }];
    if (!waitFor(sem)) {
        @synchronized(box) { box.abandoned = YES; }
        *why = @"Timed out waiting for SCShareableContent";
        return STATUS_TIMEOUT;
    }
    if (box.value == nil) {
        *why = box.error.localizedDescription ?: @"SCShareableContent returned nothing";
        if (isPermissionError(box.error) || !CGPreflightScreenCaptureAccess()) return STATUS_PERMISSION_DENIED;
        return STATUS_FAILED;
    }
    *out = box.value;
    return STATUS_OK;
}

// Captures with SCScreenshotManager; returns a status and a +1 image in [out].
API_AVAILABLE(macos(14.0))
static jint screenshot(SCContentFilter *filter, SCStreamConfiguration *config, CGImageRef *out, NSString **why) {
    NucleusCaptureBox *box = [NucleusCaptureBox new];
    dispatch_semaphore_t sem = dispatch_semaphore_create(0);
    [SCScreenshotManager captureImageWithFilter:filter
                                  configuration:config
                              completionHandler:^(CGImageRef image, NSError *error) {
        @synchronized(box) {
            // The image is only valid for the handler's duration: retain it for the caller,
            // unless the caller already gave up (the box then releases nothing it never got).
            if (image != NULL && !box.abandoned) box.image = CGImageRetain(image);
            box.error = error;
            box.done = YES;
        }
        dispatch_semaphore_signal(sem);
    }];
    if (!waitFor(sem)) {
        @synchronized(box) { box.abandoned = YES; }
        *why = @"Timed out waiting for SCScreenshotManager";
        return STATUS_TIMEOUT;
    }
    CGImageRef image = NULL;
    NSError *error = nil;
    @synchronized(box) {
        image = box.image;
        box.image = NULL; // ownership moves to the caller
        error = box.error;
    }
    if (image == NULL) {
        *why = error.localizedDescription ?: @"SCScreenshotManager returned no image";
        if (isPermissionError(error) || !CGPreflightScreenCaptureAccess()) return STATUS_PERMISSION_DENIED;
        return STATUS_FAILED;
    }
    *out = image;
    return STATUS_OK;
}

API_AVAILABLE(macos(14.0))
static void configureCommon(SCStreamConfiguration *config, BOOL includeCursor) {
    config.showsCursor = includeCursor;
    config.pixelFormat = kCVPixelFormatType_32BGRA;
    config.colorSpaceName = kCGColorSpaceSRGB;
    config.scalesToFit = NO;
    config.captureResolution = SCCaptureResolutionBest;
}

// ---------------------------------------------------------------------------------------------
// Displays
// ---------------------------------------------------------------------------------------------

typedef struct {
    CGRect bounds;  // points, global coordinates
    size_t widthPx;
    size_t heightPx;
} DisplayGeometry;

static BOOL displayGeometry(CGDirectDisplayID display, DisplayGeometry *out) {
    CGRect bounds = CGDisplayBounds(display);
    if (CGRectIsEmpty(bounds)) return NO;
    size_t widthPx = 0;
    size_t heightPx = 0;
    CGDisplayModeRef mode = CGDisplayCopyDisplayMode(display);
    if (mode != NULL) {
        widthPx = CGDisplayModeGetPixelWidth(mode);
        heightPx = CGDisplayModeGetPixelHeight(mode);
        CGDisplayModeRelease(mode);
    }
    if (widthPx == 0 || heightPx == 0) {
        widthPx = CGDisplayPixelsWide(display);
        heightPx = CGDisplayPixelsHigh(display);
    }
    out->bounds = bounds;
    out->widthPx = widthPx;
    out->heightPx = heightPx;
    return widthPx > 0 && heightPx > 0;
}

static BOOL isActiveDisplay(CGDirectDisplayID display) {
    CGDirectDisplayID displays[MAX_DISPLAYS];
    uint32_t count = 0;
    if (CGGetActiveDisplayList(MAX_DISPLAYS, displays, &count) != kCGErrorSuccess) return NO;
    for (uint32_t i = 0; i < count; i++) {
        if (displays[i] == display) return YES;
    }
    return NO;
}

static BOOL parseDisplayId(JNIEnv *env, jstring id, CGDirectDisplayID *out) {
    if (id == NULL) return NO;
    const char *chars = (*env)->GetStringUTFChars(env, id, NULL);
    if (chars == NULL) {
        nucleus_jni_clear_exception(env);
        return NO;
    }
    char *end = NULL;
    unsigned long long value = strtoull(chars, &end, 10);
    BOOL ok = end != chars && *end == '\0' && value <= UINT32_MAX;
    (*env)->ReleaseStringUTFChars(env, id, chars);
    if (ok) *out = (CGDirectDisplayID)value;
    return ok;
}

JNIEXPORT jint JNICALL
Java_dev_nucleusframework_screencapture_internal_NativeScreenCapture_nativeBackend(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    if (hasScreenCaptureKit()) return BACKEND_SCREEN_CAPTURE_KIT;
    if (cgCreateDisplayImageForRect() != NULL) return BACKEND_CORE_GRAPHICS;
    return BACKEND_NONE;
}

JNIEXPORT jint JNICALL
Java_dev_nucleusframework_screencapture_internal_NativeScreenCapture_nativeListDisplays(
    JNIEnv *env, jclass clazz, jobject sink, jobjectArray message) {
    (void)clazz;
    @autoreleasepool {
        CGDirectDisplayID displays[MAX_DISPLAYS];
        uint32_t count = 0;
        CGError err = CGGetActiveDisplayList(MAX_DISPLAYS, displays, &count);
        if (err != kCGErrorSuccess) {
            setMessage(env, message, [NSString stringWithFormat:@"CGGetActiveDisplayList failed: %d", err]);
            return STATUS_FAILED;
        }
        jclass sinkClass = (*env)->GetObjectClass(env, sink);
        jmethodID add = (*env)->GetMethodID(env, sinkClass, "add", "(Ljava/lang/String;Ljava/lang/String;IIIIIIFZ)V");
        if (add == NULL) {
            nucleus_jni_clear_exception(env);
            (*env)->DeleteLocalRef(env, sinkClass);
            setMessage(env, message, @"DisplayCollector.add not found");
            return STATUS_FAILED;
        }
        for (uint32_t i = 0; i < count; i++) {
            CGDirectDisplayID display = displays[i];
            DisplayGeometry geometry;
            if (!displayGeometry(display, &geometry)) continue;
            // Names come from Core Graphics only: NSScreen is AppKit state owned by the main
            // thread, and this runs on any thread.
            NSString *name = CGDisplayIsBuiltin(display)
                ? @"Built-in Display"
                : [NSString stringWithFormat:@"Display %u", display];
            NSString *idText = [NSString stringWithFormat:@"%u", display];
            jstring jid = (*env)->NewStringUTF(env, idText.UTF8String);
            jstring jname = (*env)->NewStringUTF(env, name.UTF8String);
            if (jid == NULL || jname == NULL) {
                nucleus_jni_clear_exception(env);
                if (jid != NULL) (*env)->DeleteLocalRef(env, jid);
                if (jname != NULL) (*env)->DeleteLocalRef(env, jname);
                continue;
            }
            CGRect b = geometry.bounds;
            jfloat scale = (jfloat)((CGFloat)geometry.widthPx / b.size.width);
            (*env)->CallVoidMethod(
                env, sink, add, jid, jname,
                (jint)lround(b.origin.x), (jint)lround(b.origin.y),
                (jint)lround(b.size.width), (jint)lround(b.size.height),
                (jint)geometry.widthPx, (jint)geometry.heightPx,
                scale, (jboolean)(CGDisplayIsMain(display) ? JNI_TRUE : JNI_FALSE));
            nucleus_jni_clear_exception(env);
            (*env)->DeleteLocalRef(env, jid);
            (*env)->DeleteLocalRef(env, jname);
        }
        (*env)->DeleteLocalRef(env, sinkClass);
        return STATUS_OK;
    }
}

API_AVAILABLE(macos(14.0))
static jintArray captureDisplayWithKit(
    JNIEnv *env, CGDirectDisplayID displayId, CGRect regionPx, CGFloat scale, jboolean includeCursor,
    jintArray result, jobjectArray message) {
    NSString *why = nil;
    SCShareableContent *content = nil;
    jint status = shareableContent(YES, &content, &why);
    if (status != STATUS_OK) return fail(env, result, message, status, why);

    SCDisplay *target = nil;
    for (SCDisplay *display in content.displays) {
        if (display.displayID == displayId) {
            target = display;
            break;
        }
    }
    if (target == nil) {
        return fail(env, result, message, STATUS_DISPLAY_NOT_FOUND,
                    [NSString stringWithFormat:@"ScreenCaptureKit does not list display %u", displayId]);
    }

    SCContentFilter *filter = [[SCContentFilter alloc] initWithDisplay:target excludingWindows:@[]];
    SCStreamConfiguration *config = [SCStreamConfiguration new];
    configureCommon(config, includeCursor);
    // sourceRect is in points, relative to the display.
    CGRect points = pointRectAround(regionPx, scale);
    config.width = (size_t)lround(points.size.width * scale);
    config.height = (size_t)lround(points.size.height * scale);
    config.sourceRect = points;

    CGImageRef image = NULL;
    status = screenshot(filter, config, &image, &why);
    if (status != STATUS_OK) return fail(env, result, message, status, why);
    image = cropToRegion(image, points, regionPx, scale);
    if (image == NULL) return fail(env, result, message, STATUS_FAILED, @"Cannot crop the capture to the region");
    jintArray pixels = imageToPixels(env, image, result, message);
    CGImageRelease(image);
    return pixels;
}

static jintArray captureDisplayWithCoreGraphics(
    JNIEnv *env, CGDirectDisplayID displayId, CGRect regionPx, CGFloat scale,
    jintArray result, jobjectArray message) {
    CreateDisplayImageForRectFn create = cgCreateDisplayImageForRect();
    if (create == NULL) {
        return fail(env, result, message, STATUS_UNSUPPORTED, @"CGDisplayCreateImageForRect is unavailable");
    }
    // Without the permission Core Graphics silently returns the wallpaper alone.
    if (!CGPreflightScreenCaptureAccess()) {
        return fail(env, result, message, STATUS_PERMISSION_DENIED, @"Screen recording permission is not granted");
    }
    CGRect points = pointRectAround(regionPx, scale);
    CGImageRef image = create(displayId, points);
    if (image != NULL) image = cropToRegion(image, points, regionPx, scale);
    if (image == NULL) {
        return fail(env, result, message, STATUS_FAILED, @"CGDisplayCreateImageForRect returned nothing");
    }
    jintArray pixels = imageToPixels(env, image, result, message);
    CGImageRelease(image);
    return pixels;
}

JNIEXPORT jintArray JNICALL
Java_dev_nucleusframework_screencapture_internal_NativeScreenCapture_nativeCaptureDisplay(
    JNIEnv *env, jclass clazz, jstring displayId, jint x, jint y, jint width, jint height,
    jboolean includeCursor, jintArray result, jobjectArray message) {
    (void)clazz;
    @autoreleasepool {
        CGDirectDisplayID display = 0;
        if (!parseDisplayId(env, displayId, &display) || !isActiveDisplay(display)) {
            return fail(env, result, message, STATUS_DISPLAY_NOT_FOUND, @"No active display with this id");
        }
        DisplayGeometry geometry;
        if (!displayGeometry(display, &geometry)) {
            return fail(env, result, message, STATUS_DISPLAY_NOT_FOUND, @"The display reports no geometry");
        }
        CGFloat scale = (CGFloat)geometry.widthPx / geometry.bounds.size.width;
        if (!(scale > 0)) scale = 1;

        // Region in display pixels, clipped to the display; width <= 0 is the whole display.
        long long left = 0;
        long long top = 0;
        long long right = (long long)geometry.widthPx;
        long long bottom = (long long)geometry.heightPx;
        if (width > 0 && height > 0) {
            long long rx = x;
            long long ry = y;
            long long rr = rx + width;
            long long rb = ry + height;
            if (rx > left) left = rx;
            if (ry > top) top = ry;
            if (rr < right) right = rr;
            if (rb < bottom) bottom = rb;
        }
        if (right <= left || bottom <= top) {
            return fail(env, result, message, STATUS_INVALID_REGION,
                        [NSString stringWithFormat:@"Region does not intersect the %zux%zu display", geometry.widthPx, geometry.heightPx]);
        }
        CGRect regionPx = CGRectMake((CGFloat)left, (CGFloat)top, (CGFloat)(right - left), (CGFloat)(bottom - top));

        if (hasScreenCaptureKit()) {
            if (@available(macOS 14.0, *)) {
                return captureDisplayWithKit(env, display, regionPx, scale, includeCursor, result, message);
            }
        }
        return captureDisplayWithCoreGraphics(env, display, regionPx, scale, result, message);
    }
}

// ---------------------------------------------------------------------------------------------
// Windows
// ---------------------------------------------------------------------------------------------

API_AVAILABLE(macos(14.0))
static jintArray captureWindowWithKit(
    JNIEnv *env, CGWindowID windowId, jboolean includeCursor, jintArray result, jobjectArray message) {
    NSString *why = nil;
    SCShareableContent *content = nil;
    jint status = shareableContent(NO, &content, &why);
    if (status != STATUS_OK) return fail(env, result, message, status, why);

    SCWindow *target = nil;
    for (SCWindow *window in content.windows) {
        if (window.windowID == windowId) {
            target = window;
            break;
        }
    }
    if (target == nil) {
        return fail(env, result, message, STATUS_WINDOW_NOT_FOUND,
                    [NSString stringWithFormat:@"ScreenCaptureKit does not list window %u", windowId]);
    }
    // Minimized and hidden windows are listed too, with their last contents.
    if (!target.onScreen) {
        return fail(env, result, message, STATUS_WINDOW_NOT_FOUND,
                    [NSString stringWithFormat:@"Window %u is not on screen", windowId]);
    }

    SCContentFilter *filter = [[SCContentFilter alloc] initWithDesktopIndependentWindow:target];
    CGRect rect = filter.contentRect;
    CGFloat scale = filter.pointPixelScale;
    if (!(scale > 0)) scale = 1;
    size_t w = (size_t)llround(rect.size.width * scale);
    size_t h = (size_t)llround(rect.size.height * scale);
    if (w == 0 || h == 0) {
        return fail(env, result, message, STATUS_WINDOW_NOT_FOUND, @"The window has no visible area");
    }
    SCStreamConfiguration *config = [SCStreamConfiguration new];
    configureCommon(config, includeCursor);
    config.width = w;
    config.height = h;
    config.ignoreShadowsSingleWindow = YES;

    CGImageRef image = NULL;
    status = screenshot(filter, config, &image, &why);
    if (status != STATUS_OK) return fail(env, result, message, status, why);
    jintArray pixels = imageToPixels(env, image, result, message);
    CGImageRelease(image);
    if (pixels != NULL) setScale(env, result, scale);
    return pixels;
}

// Px per point of a Core Graphics window image: its width over the window's bounds, in points.
static CGFloat coreGraphicsWindowScale(CGWindowID windowId, size_t widthPx) {
    CGFloat scale = 0;
    const void *values[] = {(const void *)(uintptr_t)windowId};
    CFArrayRef ids = CFArrayCreate(NULL, values, 1, NULL);
    CFArrayRef info = ids != NULL ? CGWindowListCreateDescriptionFromArray(ids) : NULL;
    if (info != NULL && CFArrayGetCount(info) > 0) {
        CFDictionaryRef entry = CFArrayGetValueAtIndex(info, 0);
        CFDictionaryRef boundsDict = CFDictionaryGetValue(entry, kCGWindowBounds);
        CGRect bounds;
        if (boundsDict != NULL && CGRectMakeWithDictionaryRepresentation(boundsDict, &bounds) && bounds.size.width > 0) {
            scale = (CGFloat)widthPx / bounds.size.width;
        }
    }
    if (info != NULL) CFRelease(info);
    if (ids != NULL) CFRelease(ids);
    return scale;
}

static jintArray captureWindowWithCoreGraphics(
    JNIEnv *env, CGWindowID windowId, jintArray result, jobjectArray message) {
    CreateWindowListImageFn create = cgCreateWindowListImage();
    if (create == NULL) {
        return fail(env, result, message, STATUS_UNSUPPORTED, @"CGWindowListCreateImage is unavailable");
    }
    if (!CGPreflightScreenCaptureAccess()) {
        return fail(env, result, message, STATUS_PERMISSION_DENIED, @"Screen recording permission is not granted");
    }
    CGImageRef image = create(CGRectNull, kCGWindowListOptionIncludingWindow, windowId,
                              kCGWindowImageBoundsIgnoreFraming | kCGWindowImageBestResolution);
    if (image == NULL || CGImageGetWidth(image) == 0 || CGImageGetHeight(image) == 0) {
        if (image != NULL) CGImageRelease(image);
        return fail(env, result, message, STATUS_WINDOW_NOT_FOUND,
                    [NSString stringWithFormat:@"No capturable window %u", windowId]);
    }
    jintArray pixels = imageToPixels(env, image, result, message);
    if (pixels != NULL) setScale(env, result, coreGraphicsWindowScale(windowId, CGImageGetWidth(image)));
    CGImageRelease(image);
    return pixels;
}

JNIEXPORT jintArray JNICALL
Java_dev_nucleusframework_screencapture_internal_NativeScreenCapture_nativeCaptureWindow(
    JNIEnv *env, jclass clazz, jlong windowId, jboolean includeCursor, jintArray result, jobjectArray message) {
    (void)clazz;
    @autoreleasepool {
        if (windowId <= 0 || windowId > (jlong)UINT32_MAX) {
            return fail(env, result, message, STATUS_WINDOW_NOT_FOUND, @"Not a CGWindowID");
        }
        CGWindowID window = (CGWindowID)windowId;
        if (hasScreenCaptureKit()) {
            if (@available(macOS 14.0, *)) {
                return captureWindowWithKit(env, window, includeCursor, result, message);
            }
        }
        return captureWindowWithCoreGraphics(env, window, result, message);
    }
}

// UTF-8 bytes for WindowCollector.add: NewStringUTF takes modified UTF-8, which an emoji is not.
static jbyteArray utf8Bytes(JNIEnv *env, NSString *text) {
    NSData *data = [text ?: @"" dataUsingEncoding:NSUTF8StringEncoding] ?: [NSData data];
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)data.length);
    if (bytes != NULL && data.length > 0) {
        (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)data.length, (const jbyte *)data.bytes);
    }
    return bytes;
}

JNIEXPORT jint JNICALL
Java_dev_nucleusframework_screencapture_internal_NativeScreenCapture_nativeListWindows(
    JNIEnv *env, jclass clazz, jobject sink, jobjectArray message) {
    (void)clazz;
    @autoreleasepool {
        jclass sinkClass = (*env)->GetObjectClass(env, sink);
        jmethodID add = (*env)->GetMethodID(env, sinkClass, "add", "(J[B[BJIIII)V");
        (*env)->DeleteLocalRef(env, sinkClass);
        if (add == NULL) {
            nucleus_jni_clear_exception(env);
            setMessage(env, message, @"WindowCollector.add not found");
            return STATUS_FAILED;
        }
        // Front to back. Not deprecated, unlike the window images; titles need Screen Recording.
        CFArrayRef list = CGWindowListCopyWindowInfo(
            kCGWindowListOptionOnScreenOnly | kCGWindowListExcludeDesktopElements, kCGNullWindowID);
        if (list == NULL) {
            setMessage(env, message, @"CGWindowListCopyWindowInfo returned nothing");
            return STATUS_FAILED;
        }
        NSArray *windows = CFBridgingRelease(list);
        // App windows, floating panels included; the Dock, the menu bar and above are not.
        CGWindowLevel dockLevel = CGWindowLevelForKey(kCGDockWindowLevelKey);
        for (NSDictionary *window in windows) {
            NSInteger layer = [window[(__bridge NSString *)kCGWindowLayer] integerValue];
            if (layer < 0 || layer >= dockLevel) continue;
            NSNumber *alpha = window[(__bridge NSString *)kCGWindowAlpha];
            if (alpha != nil && alpha.doubleValue <= 0) continue;
            CGRect bounds;
            NSDictionary *boundsDict = window[(__bridge NSString *)kCGWindowBounds];
            if (boundsDict == nil ||
                !CGRectMakeWithDictionaryRepresentation((__bridge CFDictionaryRef)boundsDict, &bounds) ||
                bounds.size.width < 1 || bounds.size.height < 1) {
                continue;
            }
            jbyteArray title = utf8Bytes(env, window[(__bridge NSString *)kCGWindowName]);
            jbyteArray owner = title != NULL ? utf8Bytes(env, window[(__bridge NSString *)kCGWindowOwnerName]) : NULL;
            if (title == NULL || owner == NULL) {
                if (title != NULL) (*env)->DeleteLocalRef(env, title);
                return STATUS_FAILED; // OutOfMemoryError pending: let it propagate
            }
            (*env)->CallVoidMethod(
                env, sink, add,
                (jlong)[window[(__bridge NSString *)kCGWindowNumber] longLongValue], title, owner,
                (jlong)[window[(__bridge NSString *)kCGWindowOwnerPID] longLongValue],
                (jint)lround(bounds.origin.x), (jint)lround(bounds.origin.y),
                (jint)lround(bounds.size.width), (jint)lround(bounds.size.height));
            (*env)->DeleteLocalRef(env, title);
            (*env)->DeleteLocalRef(env, owner);
            if (nucleus_jni_clear_exception(env)) {
                setMessage(env, message, @"WindowCollector.add threw");
                return STATUS_FAILED;
            }
        }
        return STATUS_OK;
    }
}

// ---------------------------------------------------------------------------------------------
// Permission
// ---------------------------------------------------------------------------------------------

JNIEXPORT jint JNICALL
Java_dev_nucleusframework_screencapture_internal_NativeScreenCapture_nativePermissionStatus(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    // The public API cannot tell "denied" from "never asked" (that is private TCC state), so a
    // missing grant reads as not determined: a request may still prompt.
    return CGPreflightScreenCaptureAccess() ? PERMISSION_GRANTED : PERMISSION_NOT_DETERMINED;
}

JNIEXPORT jint JNICALL
Java_dev_nucleusframework_screencapture_internal_NativeScreenCapture_nativeRequestPermission(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return CGRequestScreenCaptureAccess() ? PERMISSION_GRANTED : PERMISSION_DENIED;
}

JNIEXPORT jintArray JNICALL
Java_dev_nucleusframework_screencapture_internal_NativeScreenCapture_nativePortalScreenshot(
    JNIEnv *env, jclass clazz, jboolean interactive, jint timeoutMs, jintArray result, jobjectArray message) {
    (void)clazz;
    (void)interactive;
    (void)timeoutMs;
    return fail(env, result, message, STATUS_UNSUPPORTED, @"The screenshot portal is Linux-only");
}
