// clipboard.m
//
// Native macOS clipboard for Compose (no AWT toolkit on copy / paste): the
// general NSPasteboard behind `NativeTaoMacOsClipboardBridge`.
//
// Format-agnostic like `platform/windows/clipboard.rs`: list the types, read
// one type as a string or as raw bytes, publish a set of types in one
// `clearContents` transaction. Every codec (HTML fragment, RTF, PNG) lives in
// Kotlin (`TaoMacOsClipboardTransferable.kt`), except TIFF to PNG, which Skia
// cannot decode and ImageIO needs `java.desktop` for; only file URLs are
// typed here, because `readObjectsForClasses:` already resolves file
// reference URLs and multi-item pasteboards.
//
// Linked into `libnucleus_tao_dnd.dylib` with `dnd.m` (both are NSPasteboard
// code, and the JNI exports survive there, unlike in the stripped Rust
// dylib); `dnd.m` owns `JNI_OnLoad`.
//
// Threading: any thread. The pasteboard is a client of the pasteboard server
// and is used off the main thread by Compose's own reads (`Dispatchers.IO`),
// so nothing hops to the Tao thread (which would deadlock a main-thread caller
// blocking on an IO one). Every entry point drains its own autorelease pool:
// a JVM thread has none, and leaking into no pool leaks every NSData read.
//
// Strings cross JNI as UTF-16 (`GetStringChars` / `NewString`), never as
// modified UTF-8, so non-BMP characters and lone surrogates survive.

#import <Cocoa/Cocoa.h>
#include <jni.h>
#include "../jni/nucleus_window_runtime_jni.h"

// ── String helpers ──────────────────────────────────────────────────────────

static NSString *ns_string(JNIEnv *env, jstring value) {
    if (value == NULL) return nil;
    const jchar *chars = (*env)->GetStringChars(env, value, NULL);
    if (chars == NULL) return nil;
    NSString *result = [NSString stringWithCharacters:(const unichar *)chars
                                               length:(NSUInteger)(*env)->GetStringLength(env, value)];
    (*env)->ReleaseStringChars(env, value, chars);
    return result;
}

static jstring j_string(JNIEnv *env, NSString *value) {
    if (value == nil) return NULL;
    NSUInteger length = value.length;
    unichar *buffer = malloc(MAX(length, 1) * sizeof(unichar));
    if (buffer == NULL) return NULL;
    [value getCharacters:buffer range:NSMakeRange(0, length)];
    jstring result = (*env)->NewString(env, (const jchar *)buffer, (jsize)length);
    free(buffer);
    return result;
}

static jobjectArray j_string_array(JNIEnv *env, NSArray<NSString *> *values) {
    jclass stringClass = (*env)->FindClass(env, "java/lang/String");
    if (stringClass == NULL) return NULL;
    jobjectArray array = (*env)->NewObjectArray(env, (jsize)values.count, stringClass, NULL);
    (*env)->DeleteLocalRef(env, stringClass);
    if (array == NULL) return NULL;
    for (NSUInteger i = 0; i < values.count; i++) {
        jstring item = j_string(env, values[i]);
        if (item == NULL) return NULL; // pending OutOfMemoryError
        (*env)->SetObjectArrayElement(env, array, (jsize)i, item);
        (*env)->DeleteLocalRef(env, item);
    }
    return array;
}

/** `String[]` → NSArray; nil when [array] is null or an element is. */
static NSArray<NSString *> *ns_string_array(JNIEnv *env, jobjectArray array) {
    if (array == NULL) return nil;
    jsize count = (*env)->GetArrayLength(env, array);
    NSMutableArray<NSString *> *result = [NSMutableArray arrayWithCapacity:(NSUInteger)count];
    for (jsize i = 0; i < count; i++) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, array, i);
        NSString *value = ns_string(env, item);
        if (item != NULL) (*env)->DeleteLocalRef(env, item);
        if (value == nil) return nil;
        [result addObject:value];
    }
    return result;
}

static jbyteArray j_bytes(JNIEnv *env, NSData *data) {
    if (data == nil || data.length > INT32_MAX) return NULL;
    jbyteArray result = (*env)->NewByteArray(env, (jsize)data.length);
    if (result == NULL) return NULL;
    (*env)->SetByteArrayRegion(env, result, 0, (jsize)data.length, (const jbyte *)data.bytes);
    return result;
}

static NSPasteboard *pasteboard(void) {
    return [NSPasteboard generalPasteboard];
}

#define BRIDGE(name) Java_dev_nucleusframework_window_tao_ffi_NativeTaoMacOsClipboardBridge_##name

// ── Reads ───────────────────────────────────────────────────────────────────

/** `changeCount`: bumped by every `clearContents`, from any process. */
JNIEXPORT jlong JNICALL BRIDGE(nativeChangeCount)(JNIEnv *env, jclass clazz) {
    @autoreleasepool {
        @try {
            return (jlong)pasteboard().changeCount;
        } @catch (NSException *e) {
            return 0;
        }
    }
}

/** The types the pasteboard offers (its first item's, plus convertible ones). Null on failure. */
JNIEXPORT jobjectArray JNICALL BRIDGE(nativeTypes)(JNIEnv *env, jclass clazz) {
    @autoreleasepool {
        @try {
            NSArray<NSPasteboardType> *types = pasteboard().types;
            return types == nil ? NULL : j_string_array(env, types);
        } @catch (NSException *e) {
            return NULL;
        }
    }
}

/** `stringForType:`, which decodes text types (UTF-8 / UTF-16 representations). Null when absent. */
JNIEXPORT jstring JNICALL BRIDGE(nativeReadString)(JNIEnv *env, jclass clazz, jstring type) {
    @autoreleasepool {
        @try {
            NSString *pbType = ns_string(env, type);
            return pbType == nil ? NULL : j_string(env, [pasteboard() stringForType:pbType]);
        } @catch (NSException *e) {
            return NULL;
        }
    }
}

/** `dataForType:` as raw bytes. Null when absent. */
JNIEXPORT jbyteArray JNICALL BRIDGE(nativeReadData)(JNIEnv *env, jclass clazz, jstring type) {
    @autoreleasepool {
        @try {
            NSString *pbType = ns_string(env, type);
            NSData *data = pbType == nil ? nil : [pasteboard() dataForType:pbType];
            return j_bytes(env, data);
        } @catch (NSException *e) {
            return NULL;
        }
    }
}

/** `public.tiff` re-encoded as PNG, for runtimes without ImageIO. Null when absent or undecodable. */
JNIEXPORT jbyteArray JNICALL BRIDGE(nativeReadTiffAsPng)(JNIEnv *env, jclass clazz) {
    @autoreleasepool {
        @try {
            NSData *tiff = [pasteboard() dataForType:NSPasteboardTypeTIFF];
            NSBitmapImageRep *image = tiff == nil ? nil : [NSBitmapImageRep imageRepWithData:tiff];
            return j_bytes(env, [image representationUsingType:NSBitmapImageFileTypePNG properties:@{}]);
        } @catch (NSException *e) {
            return NULL;
        }
    }
}

/** Every file URL on the pasteboard (one per item) as an absolute path. Null when there is none. */
JNIEXPORT jobjectArray JNICALL BRIDGE(nativeReadFileList)(JNIEnv *env, jclass clazz) {
    @autoreleasepool {
        @try {
            NSArray<NSURL *> *urls =
                [pasteboard() readObjectsForClasses:@[ [NSURL class] ]
                                            options:@{NSPasteboardURLReadingFileURLsOnlyKey : @YES}];
            if (urls.count == 0) return NULL;
            NSMutableArray<NSString *> *paths = [NSMutableArray arrayWithCapacity:urls.count];
            for (NSURL *url in urls) {
                NSString *path = url.filePathURL.path;
                if (path != nil) [paths addObject:path];
            }
            return paths.count == 0 ? NULL : j_string_array(env, paths);
        } @catch (NSException *e) {
            return NULL;
        }
    }
}

// ── Writes ──────────────────────────────────────────────────────────────────

/**
 * Empties the pasteboard and publishes, in one transaction:
 * - one item per path of [files] (a `public.file-url`), when non-null;
 * - `types[i]` = `data[i]` on the first item (a new one when there is no
 *   file), in that order, which is the order readers see. Text types are
 *   UTF-8 bytes, which is what `setString:forType:` stores for them.
 *
 * Returns the `changeCount` the write produced, or -1 when nothing was
 * published (malformed arguments, or the pasteboard refused the items).
 */
JNIEXPORT jlong JNICALL BRIDGE(nativeWrite)(
    JNIEnv *env, jclass clazz, jobjectArray types, jobjectArray data, jobjectArray files) {
    @autoreleasepool {
        @try {
            NSArray<NSString *> *typeList = ns_string_array(env, types);
            if (typeList == nil || data == NULL) return -1;
            if ((jsize)typeList.count != (*env)->GetArrayLength(env, data)) return -1;
            NSArray<NSString *> *paths = files == NULL ? @[] : ns_string_array(env, files);
            if (paths == nil) return -1;

            NSMutableArray<NSPasteboardItem *> *items = [NSMutableArray array];
            for (NSString *path in paths) {
                NSPasteboardItem *item = [[NSPasteboardItem alloc] init];
                [item setString:[NSURL fileURLWithPath:path].absoluteString forType:NSPasteboardTypeFileURL];
                [items addObject:item];
            }
            if (items.count == 0) [items addObject:[[NSPasteboardItem alloc] init]];
            NSPasteboardItem *first = items[0];
            for (NSUInteger i = 0; i < typeList.count; i++) {
                jbyteArray bytes = (jbyteArray)(*env)->GetObjectArrayElement(env, data, (jsize)i);
                if (bytes == NULL) return -1;
                jsize length = (*env)->GetArrayLength(env, bytes);
                NSMutableData *value = [NSMutableData dataWithLength:(NSUInteger)length];
                (*env)->GetByteArrayRegion(env, bytes, 0, length, (jbyte *)value.mutableBytes);
                (*env)->DeleteLocalRef(env, bytes);
                [first setData:value forType:typeList[i]];
            }

            NSPasteboard *pb = pasteboard();
            [pb clearContents];
            if (![pb writeObjects:items]) return -1;
            return (jlong)pb.changeCount;
        } @catch (NSException *e) {
            return -1;
        }
    }
}

/** Empties the pasteboard; the new `changeCount`, or -1 on failure. */
JNIEXPORT jlong JNICALL BRIDGE(nativeClear)(JNIEnv *env, jclass clazz) {
    @autoreleasepool {
        @try {
            return (jlong)[pasteboard() clearContents];
        } @catch (NSException *e) {
            return -1;
        }
    }
}
