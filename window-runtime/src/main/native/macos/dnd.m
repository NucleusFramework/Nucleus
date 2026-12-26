// dnd.m
//
// Inbound + outbound OS drag-and-drop for the Tao macOS backend.
//
// Mirrors `windows/nucleus_tao_dnd.c` semantically:
//   - JNI exports `nativeRegister`, `nativeRevoke`, `nativeStartDrag` reachable
//     from `NativeTaoMacOsDndBridge` on the Kotlin side.
//   - Inbound: swizzles the Tao NSView's <NSDraggingDestination> protocol
//     methods (draggingEntered/Updated/Exited, prepareForDragOperation,
//     performDragOperation) to forward into a per-view Java callback.
//   - Outbound: spins up a `<NSDraggingSource>` carrying file URLs and/or
//     plain text, then drives `beginDraggingSessionWithItems:event:source:`
//     and pumps the AppKit run loop until the session ends so the call is
//     synchronous (matches the contract of Win32's `DoDragDrop`).
//
// Shipped as a separate `libnucleus_tao_dnd.dylib` so the JNI exports survive
// the Rust `cdylib`'s release-mode symbol stripping (see Cargo.toml `strip =
// "symbols"`). Loaded by `NativeLibraryLoader.load("nucleus_tao_dnd")`.
//
// Threading: every entry point runs on the macOS main thread (= Tao event-loop
// thread = Compose dispatcher thread). AttachCurrentThread is defensive — the
// main thread is already attached after `JNI_OnLoad`.

#import <Cocoa/Cocoa.h>
#import <objc/runtime.h>
#import <objc/message.h>
#include <jni.h>
#include "../jni/nucleus_window_runtime_jni.h"
#include "../../../../../native-common/nucleus_jni.h"
#include <stdint.h>
#include <string.h>

// ── JNI plumbing ────────────────────────────────────────────────────────────

static JavaVM *g_vm = NULL;

// Cached Kotlin callback class + method IDs (resolved on first register).
static jclass    g_callback_class       = NULL; // GlobalRef
static jmethodID g_method_on_enter      = NULL; // (JIIIZ)I  nsView, x, y, modState, hasData → effect
static jmethodID g_method_on_over       = NULL; // (JIIIZ)I
static jmethodID g_method_on_leave      = NULL; // (J)V
static jmethodID g_method_on_drop       = NULL; // (JIII[String;String;[String;)I  … files, text, uris
static jmethodID g_method_on_data       = NULL; // (J[String;String;[String;)V  nsView, files, text, uris

#define DROP_EFFECT_NONE 0
#define DROP_EFFECT_COPY 1
#define DROP_EFFECT_MOVE 2
#define DROP_EFFECT_LINK 4

static JNIEnv *attach_thread(BOOL *attachedHere) {
    JNIEnv *env = NULL;
    if (!g_vm) { *attachedHere = NO; return NULL; }
    jint rc = (*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_8);
    if (rc == JNI_EDETACHED) {
        if ((*g_vm)->AttachCurrentThread(g_vm, (void **)&env, NULL) != 0) {
            *attachedHere = NO;
            return NULL;
        }
        *attachedHere = YES;
    } else {
        *attachedHere = NO;
    }
    return env;
}

static void detach_if_needed(BOOL attachedHere) {
    if (attachedHere && g_vm) (*g_vm)->DetachCurrentThread(g_vm);
}

// Resolves the Kotlin callback class & methods. Idempotent.
static BOOL ensure_callback_methods(JNIEnv *env, jobject callback) {
    if (g_callback_class && g_method_on_data && g_method_on_enter && g_method_on_over &&
        g_method_on_leave && g_method_on_drop) return YES;

    jclass local = (*env)->GetObjectClass(env, callback);
    if (!local) return NO;
    g_callback_class = (jclass)(*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    if (!g_callback_class) return NO;

    g_method_on_enter = (*env)->GetMethodID(env, g_callback_class, "onDragEnter", "(JIIIZ)I");
    g_method_on_data  = (*env)->GetMethodID(env, g_callback_class, "onDragData",
        "(J[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;)V");
    g_method_on_over  = (*env)->GetMethodID(env, g_callback_class, "onDragOver",  "(JIIIZ)I");
    g_method_on_leave = (*env)->GetMethodID(env, g_callback_class, "onDragLeave", "(J)V");
    g_method_on_drop  = (*env)->GetMethodID(env, g_callback_class, "onDrop",
        "(JIII[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;)I");

    return g_method_on_data && g_method_on_enter && g_method_on_over &&
           g_method_on_leave && g_method_on_drop;
}

// ── Per-view associated state ──────────────────────────────────────────────

// Stored on the NSView via objc_setAssociatedObject so the swizzled methods
// can find the Java callback to invoke. One instance per registered view.
@interface NucleusDndState : NSObject
@property(nonatomic, assign) jobject callbackRef; // GlobalRef
@property(nonatomic, assign) BOOL    hasAcceptableData;
// The embedded native view (a `NativeView` below the Compose surface) the
// current drag is over, which gets the dragging calls instead of Compose
// (#1005). Weak: a view removed mid-drag just stops receiving them.
@property(nonatomic, weak)   NSView *nativeTarget;
@end

@implementation NucleusDndState
- (void)dealloc {
    if (_callbackRef && g_vm) {
        BOOL attached = NO;
        JNIEnv *env = attach_thread(&attached);
        if (env) (*env)->DeleteGlobalRef(env, _callbackRef);
        detach_if_needed(attached);
    }
}
@end

static const void *kNucleusDndStateKey = &kNucleusDndStateKey;

static NucleusDndState *state_for_view(NSView *view) {
    return objc_getAssociatedObject(view, kNucleusDndStateKey);
}

// ── Pasteboard helpers ─────────────────────────────────────────────────────

// Returns YES if the pasteboard carries at least one file URL (Cocoa's
// dragging API uses `NSPasteboardTypeFileURL`; legacy `NSFilenamesPboardType`
// is tolerated for older drag sources).
static BOOL pasteboard_has_files(NSPasteboard *pb) {
    if (!pb) return NO;
    NSArray<NSString *> *types = [pb types];
    if ([types containsObject:NSPasteboardTypeFileURL]) return YES;
    if ([types containsObject:(NSString *)kUTTypeFileURL]) return YES;
    if ([types containsObject:@"NSFilenamesPboardType"]) return YES;
    return NO;
}

// Plain text offered by the drag source (a selection from TextEdit or a
// browser, the title a browser attaches to a link), or nil when it offers
// none or an empty string.
static NSString *pasteboard_text(NSPasteboard *pb) {
    if (!pb) return nil;
    NSString *text = [pb stringForType:NSPasteboardTypeString];
    return text.length > 0 ? text : nil;
}

// The non-file URLs on the pasteboard (a link, an address-bar URL), in the
// order the source listed them. File URLs are left to `extract_files`.
static NSArray<NSString *> *pasteboard_uris(NSPasteboard *pb) {
    NSMutableArray<NSString *> *uris = [NSMutableArray array];
    if (!pb) return uris;
    NSArray<NSURL *> *urls = [pb readObjectsForClasses:@[[NSURL class]] options:nil];
    for (NSURL *u in urls) {
        if (u.isFileURL) continue;
        NSString *s = u.absoluteString;
        if (s.length > 0) [uris addObject:s];
    }
    return uris;
}

// Whether the drag carries anything the Kotlin side can deliver: files, text
// or non-file URLs. Mirrors the Windows bridge's `hasData` (#930, #1022).
static BOOL pasteboard_has_data(NSPasteboard *pb) {
    if (!pb) return NO;
    if (pasteboard_has_files(pb)) return YES;
    if (pasteboard_text(pb)) return YES;
    return pasteboard_uris(pb).count > 0;
}

// NSString → jstring through UTF-16, so non-BMP characters survive (the
// modified UTF-8 `NewStringUTF` expects would mangle them).
static jstring new_jstring(JNIEnv *env, NSString *s) {
    if (!s) return NULL;
    NSUInteger len = s.length;
    if (len == 0) return (*env)->NewString(env, NULL, 0);
    jchar *characters = malloc(len * sizeof(jchar));
    if (!characters) return NULL;
    [s getCharacters:characters range:NSMakeRange(0, len)];
    jstring js = (*env)->NewString(env, characters, (jsize)len);
    free(characters);
    return js;
}

// Java String[] from an NSString array, or NULL when it is empty.
static jobjectArray new_jstring_array(JNIEnv *env, NSArray<NSString *> *strings) {
    if (strings.count == 0) return NULL;
    jclass strClass = (*env)->FindClass(env, "java/lang/String");
    if (!strClass) return NULL;
    jobjectArray result = (*env)->NewObjectArray(env, (jsize)strings.count, strClass, NULL);
    (*env)->DeleteLocalRef(env, strClass);
    if (!result) return NULL;
    for (NSUInteger i = 0; i < strings.count; ++i) {
        jstring js = new_jstring(env, strings[i]);
        if (js) {
            (*env)->SetObjectArrayElement(env, result, (jsize)i, js);
            (*env)->DeleteLocalRef(env, js);
        }
    }
    return result;
}

// Materializes a Java String[] of file paths from the dragging pasteboard.
// Returns NULL when no file is present.
static jobjectArray extract_files(JNIEnv *env, NSPasteboard *pb) {
    if (!pb) return NULL;

    NSArray<NSURL *> *urls = [pb readObjectsForClasses:@[[NSURL class]]
                                               options:@{ NSPasteboardURLReadingFileURLsOnlyKey : @YES }];
    NSMutableArray<NSString *> *paths = [NSMutableArray arrayWithCapacity:urls.count];
    for (NSURL *u in urls) {
        if (u.isFileURL && u.path) [paths addObject:u.path];
    }
    if (paths.count == 0) {
        // Fallback: legacy NSFilenamesPboardType (string-array property list).
        NSArray *legacy = [pb propertyListForType:@"NSFilenamesPboardType"];
        if ([legacy isKindOfClass:[NSArray class]]) {
            for (id p in legacy) {
                if ([p isKindOfClass:[NSString class]]) [paths addObject:(NSString *)p];
            }
        }
    }
    return new_jstring_array(env, paths);
}

// Plain text as a Java String, or NULL.
static jstring extract_text(JNIEnv *env, NSPasteboard *pb) {
    return new_jstring(env, pasteboard_text(pb));
}

// Non-file URLs as a Java String[], or NULL.
static jobjectArray extract_uris(JNIEnv *env, NSPasteboard *pb) {
    return new_jstring_array(env, pasteboard_uris(pb));
}

// jstring → NSString through UTF-16. `GetStringUTFChars` hands out modified
// UTF-8, which encodes a non-BMP character as two surrogates that
// `stringWithUTF8String:` rejects: an emoji in a dragged text or path made
// the whole string nil.
static NSString *ns_string(JNIEnv *env, jstring js) {
    if (!js) return nil;
    const jchar *chars = (*env)->GetStringChars(env, js, NULL);
    if (!chars) return nil;
    NSString *s = [NSString stringWithCharacters:(const unichar *)chars
                                          length:(NSUInteger)(*env)->GetStringLength(env, js)];
    (*env)->ReleaseStringChars(env, js, chars);
    return s;
}

static void delete_local(JNIEnv *env, jobject ref) {
    if (ref) (*env)->DeleteLocalRef(env, ref);
}

// Converts a window-coordinate point (returned by `draggingLocation`) to
// physical pixels with a top-left origin so it matches what Compose receives
// from the Tao mouse pipeline.
static void window_point_to_root_pixels(NSView *view, NSPoint windowPt, jint *outX, jint *outY) {
    NSPoint local = [view convertPoint:windowPt fromView:nil];
    if (![view isFlipped]) {
        // AppKit default: bottom-left origin → flip to top-left.
        local.y = view.bounds.size.height - local.y;
    }
    NSPoint backing = [view convertPointToBacking:local];
    // `convertPointToBacking:` may return negative Y on flipped views — guard.
    *outX = (jint)lround(backing.x);
    *outY = (jint)lround(backing.y < 0 ? -backing.y : backing.y);
}

// ── NSDraggingDestination override (swizzled onto the Tao view class) ──────

// Tao 0.35 registers `NSPasteboardTypeFileURL` and implements the dragging
// destination methods so it can emit `WindowEvent::FileDropped`. We override
// the four hook methods on the view's class via `class_replaceMethod` so all
// callbacks come straight to us. The Tao file-drop event no longer fires for
// that view — intentional, we now own inbound DnD end-to-end.
//
// The `compose_*` functions below deliver a drag to Compose; the `nucleus_*`
// methods installed on the class first route it to an embedded native view
// when the drag is over one (see `native_drag_destination`).

static NSDragOperation compose_draggingEntered(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd;
    NSView *view = (NSView *)self;
    NucleusDndState *st = state_for_view(view);
    if (!st || !st.callbackRef) return NSDragOperationNone;

    NSPasteboard *pb = [sender draggingPasteboard];
    st.hasAcceptableData = pasteboard_has_data(pb);
    if (!st.hasAcceptableData) return NSDragOperationNone;

    BOOL attached = NO;
    JNIEnv *env = attach_thread(&attached);
    if (!env) return NSDragOperationNone;

    jint x, y;
    window_point_to_root_pixels(view, [sender draggingLocation], &x, &y);

    // Hover preview: what the target sees in onEntered / onMoved.
    jobjectArray files = extract_files(env, pb);
    jstring      text  = extract_text(env, pb);
    jobjectArray uris  = extract_uris(env, pb);
    if (g_method_on_data) {
        (*env)->CallVoidMethod(env, st.callbackRef, g_method_on_data,
                              (jlong)(intptr_t)view, files, text, uris);
        nucleus_jni_clear_exception(env);
    }
    delete_local(env, files);
    delete_local(env, text);
    delete_local(env, uris);

    jint effect = DROP_EFFECT_COPY;
    if (g_method_on_enter) {
        effect = (*env)->CallIntMethod(env, st.callbackRef, g_method_on_enter,
                                       (jlong)(intptr_t)view, x, y, (jint)0, JNI_TRUE);
        if (nucleus_jni_clear_exception(env)) {
            effect = DROP_EFFECT_NONE;
        }
    }
    detach_if_needed(attached);
    return (effect == DROP_EFFECT_COPY) ? NSDragOperationCopy : NSDragOperationNone;
}

static NSDragOperation compose_draggingUpdated(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd;
    NSView *view = (NSView *)self;
    NucleusDndState *st = state_for_view(view);
    if (!st || !st.callbackRef || !st.hasAcceptableData) return NSDragOperationNone;

    BOOL attached = NO;
    JNIEnv *env = attach_thread(&attached);
    if (!env) return NSDragOperationNone;

    jint x, y;
    window_point_to_root_pixels(view, [sender draggingLocation], &x, &y);

    jint effect = DROP_EFFECT_COPY;
    if (g_method_on_over) {
        effect = (*env)->CallIntMethod(env, st.callbackRef, g_method_on_over,
                                       (jlong)(intptr_t)view, x, y, (jint)0, JNI_TRUE);
        if (nucleus_jni_clear_exception(env)) {
            effect = DROP_EFFECT_NONE;
        }
    }
    detach_if_needed(attached);
    return (effect == DROP_EFFECT_COPY) ? NSDragOperationCopy : NSDragOperationNone;
}

static void compose_draggingExited(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd; (void)sender;
    NSView *view = (NSView *)self;
    NucleusDndState *st = state_for_view(view);
    if (!st || !st.callbackRef) return;
    st.hasAcceptableData = NO;

    BOOL attached = NO;
    JNIEnv *env = attach_thread(&attached);
    if (env && g_method_on_leave) {
        (*env)->CallVoidMethod(env, st.callbackRef, g_method_on_leave,
                               (jlong)(intptr_t)view);
        nucleus_jni_clear_exception(env);
    }
    detach_if_needed(attached);
}

static BOOL compose_prepareForDragOperation(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd; (void)sender;
    NSView *view = (NSView *)self;
    NucleusDndState *st = state_for_view(view);
    return st && st.callbackRef && st.hasAcceptableData;
}

static BOOL compose_performDragOperation(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd;
    NSView *view = (NSView *)self;
    NucleusDndState *st = state_for_view(view);
    if (!st || !st.callbackRef) return NO;

    BOOL attached = NO;
    JNIEnv *env = attach_thread(&attached);
    if (!env) { st.hasAcceptableData = NO; return NO; }

    NSPasteboard *pb = [sender draggingPasteboard];
    jobjectArray files = extract_files(env, pb);
    jstring      text  = extract_text(env, pb);
    jobjectArray uris  = extract_uris(env, pb);
    jint x, y;
    window_point_to_root_pixels(view, [sender draggingLocation], &x, &y);

    jint effect = DROP_EFFECT_NONE;
    if (g_method_on_drop) {
        effect = (*env)->CallIntMethod(env, st.callbackRef, g_method_on_drop,
                                       (jlong)(intptr_t)view, x, y, (jint)0, files, text, uris);
        if (nucleus_jni_clear_exception(env)) {
            effect = DROP_EFFECT_NONE;
        }
    }
    delete_local(env, files);
    delete_local(env, text);
    delete_local(env, uris);
    detach_if_needed(attached);
    st.hasAcceptableData = NO;
    return effect != DROP_EFFECT_NONE;
}

// ── Embedded native views (#1005) ──────────────────────────────────────────
//
// A `NativeView` (a WKWebView, an AVPlayerView, …) sits *below* the Tao
// content view, a sibling in the window's frame view, and shows through a hole
// Compose leaves in its surface (`native_view.m`). The content view covers the
// whole window and is registered for drags, so AppKit hands it every drag and
// the embedded view, although registered itself, never saw one: a page's drop
// zone got nothing. Pointer events reach such a view through the NativeView
// replay; drags are routed here instead, natively, since AppKit expects a
// synchronous answer and the NSDraggingInfo itself is what the view needs.
//
// Over an embedded view that takes the drag's types, the dragging calls go to
// it (with the same NSDraggingInfo, whose location is window-relative) and
// Compose sees the drag leave; back over Compose, the view sees it leave and
// Compose sees it enter. Compose content drawn over an embedded view does not
// take drags there (as with a browser's iframe, the view wins its rect).

// Whether [view] is registered for one of the types the drag offers.
static BOOL view_takes_drag(NSView *view, NSArray<NSPasteboardType> *offered) {
    NSArray<NSPasteboardType> *registered = view.registeredDraggedTypes;
    if (registered.count == 0 || offered.count == 0) return NO;
    for (NSPasteboardType type in offered) {
        if ([registered containsObject:type]) return YES;
    }
    return NO;
}

// The view under the drag inside an embedded native view below [content] that
// takes the drag, or nil when the drag is over Compose. Like AppKit's own
// lookup: the hit view, else its nearest ancestor (up to the embedded root)
// registered for one of the offered types. Siblings below the content view
// are tried topmost first; one that takes nothing (a glass backdrop) is
// passed over.
static NSView *native_drag_destination(NSView *content, id<NSDraggingInfo> info) {
    NSView *frameView = content.superview;
    if (frameView == nil || content.window == nil) return nil;
    NSArray<NSView *> *siblings = frameView.subviews;
    NSUInteger index = [siblings indexOfObjectIdenticalTo:content];
    if (index == NSNotFound || index == 0) return nil;

    NSArray<NSPasteboardType> *offered = info.draggingPasteboard.types;
    NSPoint inFrame = [frameView convertPoint:info.draggingLocation fromView:nil];
    for (NSInteger i = (NSInteger)index - 1; i >= 0; --i) {
        NSView *child = siblings[(NSUInteger)i];
        if (child.hidden) continue;
        NSView *hit = [child hitTest:inFrame];
        for (NSView *v = hit; v != nil; v = v.superview) {
            if (view_takes_drag(v, offered)) return v;
            if (v == child) break;
        }
    }
    return nil;
}

// The drag left [target] (or [target] stopped wanting it).
static void native_exited(NSView *target, id<NSDraggingInfo> sender) {
    if ([target respondsToSelector:@selector(draggingExited:)]) [target draggingExited:sender];
}

static NSDragOperation native_entered(NSView *target, id<NSDraggingInfo> sender) {
    if ([target respondsToSelector:@selector(draggingEntered:)]) return [target draggingEntered:sender];
    return NSDragOperationNone;
}

// Hands the drag to whichever destination is under it now, telling the
// previous one it left. Returns YES when the destination changed, with the
// new one's entered answer in [outOperation].
static BOOL retarget(NSView *view, NucleusDndState *st, id<NSDraggingInfo> sender,
                     NSDragOperation *outOperation) {
    NSView *target = native_drag_destination(view, sender);
    NSView *previous = st.nativeTarget;
    if (target == previous) return NO;

    if (previous != nil) {
        st.nativeTarget = nil;
        native_exited(previous, sender);
    } else if (st.hasAcceptableData) {
        compose_draggingExited(view, NULL, sender);
    }

    if (target != nil) {
        st.nativeTarget = target;
        *outOperation = native_entered(target, sender);
    } else {
        *outOperation = compose_draggingEntered(view, NULL, sender);
    }
    return YES;
}

static NSDragOperation nucleus_draggingEntered(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd;
    NSView *view = (NSView *)self;
    NucleusDndState *st = state_for_view(view);
    if (!st || !st.callbackRef) return NSDragOperationNone;
    // A new drag: nothing from a previous one is current.
    NSView *target = native_drag_destination(view, sender);
    st.nativeTarget = target;
    if (target != nil) {
        st.hasAcceptableData = NO;
        return native_entered(target, sender);
    }
    return compose_draggingEntered(view, NULL, sender);
}

static NSDragOperation nucleus_draggingUpdated(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd;
    NSView *view = (NSView *)self;
    NucleusDndState *st = state_for_view(view);
    if (!st || !st.callbackRef) return NSDragOperationNone;
    NSDragOperation operation = NSDragOperationNone;
    if (retarget(view, st, sender, &operation)) return operation;
    NSView *target = st.nativeTarget;
    if (target != nil) {
        if ([target respondsToSelector:@selector(draggingUpdated:)]) return [target draggingUpdated:sender];
        return native_entered(target, sender);
    }
    return compose_draggingUpdated(view, NULL, sender);
}

static void nucleus_draggingExited(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd;
    NSView *view = (NSView *)self;
    NucleusDndState *st = state_for_view(view);
    if (!st) return;
    NSView *target = st.nativeTarget;
    st.nativeTarget = nil;
    if (target != nil) {
        native_exited(target, sender);
        return;
    }
    compose_draggingExited(self, _cmd, sender);
}

static BOOL nucleus_prepareForDragOperation(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    NucleusDndState *st = state_for_view((NSView *)self);
    NSView *target = st.nativeTarget;
    if (target != nil) {
        if ([target respondsToSelector:@selector(prepareForDragOperation:)]) {
            return [target prepareForDragOperation:sender];
        }
        return YES;
    }
    return compose_prepareForDragOperation(self, _cmd, sender);
}

static BOOL nucleus_performDragOperation(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    NucleusDndState *st = state_for_view((NSView *)self);
    NSView *target = st.nativeTarget;
    if (target != nil) {
        // Kept until concludeDragOperation: / draggingEnded:, which go to it too.
        if ([target respondsToSelector:@selector(performDragOperation:)]) {
            return [target performDragOperation:sender];
        }
        return NO;
    }
    return compose_performDragOperation(self, _cmd, sender);
}

// Compose needs neither; an embedded view may (WebKit ends the page's drag in
// concludeDragOperation:).
static void nucleus_concludeDragOperation(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd;
    NucleusDndState *st = state_for_view((NSView *)self);
    NSView *target = st.nativeTarget;
    if (target != nil && [target respondsToSelector:@selector(concludeDragOperation:)]) {
        [target concludeDragOperation:sender];
    }
}

static void nucleus_draggingEnded(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd;
    NucleusDndState *st = state_for_view((NSView *)self);
    if (!st) return;
    NSView *target = st.nativeTarget;
    st.nativeTarget = nil;
    if (target != nil && [target respondsToSelector:@selector(draggingEnded:)]) {
        [target draggingEnded:sender];
    }
}

static void nucleus_updateDraggingItemsForDrag(id self, SEL _cmd, id<NSDraggingInfo> sender) {
    (void)_cmd;
    NucleusDndState *st = state_for_view((NSView *)self);
    NSView *target = st.nativeTarget;
    if (target != nil && [target respondsToSelector:@selector(updateDraggingItemsForDrag:)]) {
        [target updateDraggingItemsForDrag:sender];
    }
}

// Swaps the NSDraggingDestination methods on the view's class. Idempotent
// per class via an associated marker — repeated `class_replaceMethod` calls are
// safe but we avoid the redundant work.
static void install_dragging_destination_overrides(NSView *view) {
    Class cls = object_getClass(view);
    static const void *kInstalledKey = &kInstalledKey;
    if (objc_getAssociatedObject(cls, kInstalledKey)) return;

    class_replaceMethod(cls, @selector(draggingEntered:),
                        (IMP)nucleus_draggingEntered, "L@:@");
    class_replaceMethod(cls, @selector(draggingUpdated:),
                        (IMP)nucleus_draggingUpdated, "L@:@");
    class_replaceMethod(cls, @selector(draggingExited:),
                        (IMP)nucleus_draggingExited, "v@:@");
    class_replaceMethod(cls, @selector(prepareForDragOperation:),
                        (IMP)nucleus_prepareForDragOperation, "B@:@");
    class_replaceMethod(cls, @selector(performDragOperation:),
                        (IMP)nucleus_performDragOperation, "B@:@");
    class_replaceMethod(cls, @selector(concludeDragOperation:),
                        (IMP)nucleus_concludeDragOperation, "v@:@");
    class_replaceMethod(cls, @selector(draggingEnded:),
                        (IMP)nucleus_draggingEnded, "v@:@");
    class_replaceMethod(cls, @selector(updateDraggingItemsForDrag:),
                        (IMP)nucleus_updateDraggingItemsForDrag, "v@:@");

    objc_setAssociatedObject(cls, kInstalledKey, @YES, OBJC_ASSOCIATION_RETAIN);
}

// ── Outbound: NSDraggingSource ─────────────────────────────────────────────

@interface NucleusDraggingSource : NSObject <NSDraggingSource> {
    @public
    NSDragOperation _allowed;
    NSDragOperation _resultOperation;
    BOOL            _done;
}
@end

@implementation NucleusDraggingSource
- (NSDragOperation)draggingSession:(NSDraggingSession *)session
    sourceOperationMaskForDraggingContext:(NSDraggingContext)context {
    (void)session; (void)context;
    return _allowed;
}

- (void)draggingSession:(NSDraggingSession *)session
           endedAtPoint:(NSPoint)screenPoint
              operation:(NSDragOperation)operation {
    (void)session; (void)screenPoint;
    _resultOperation = operation;
    _done = YES;
}
@end

// Captures the most recent NSLeftMouseDown so beginDraggingSession can be
// driven with the originating event (see window_drag.m for the rationale).
static id sMouseDownMonitor = nil;
static NSEvent *sLastMouseDownEvent = nil;
static NSLock *sMouseDownLock = nil;

static void ensure_mouse_monitor(void) {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        sMouseDownLock = [[NSLock alloc] init];
    });
    if (sMouseDownMonitor != nil) return;
    if (![NSThread isMainThread]) {
        dispatch_sync(dispatch_get_main_queue(), ^{ ensure_mouse_monitor(); });
        return;
    }
    if (sMouseDownMonitor != nil) return;
    sMouseDownMonitor = [NSEvent
        addLocalMonitorForEventsMatchingMask:NSEventMaskLeftMouseDown
        handler:^NSEvent * _Nullable(NSEvent * _Nonnull event) {
            [sMouseDownLock lock];
            sLastMouseDownEvent = event;
            [sMouseDownLock unlock];
            return event;
        }];
}

static NSDragOperation map_allowed(jint allowed_mask) {
    NSDragOperation op = NSDragOperationNone;
    if (allowed_mask & DROP_EFFECT_COPY) op |= NSDragOperationCopy;
    if (allowed_mask & DROP_EFFECT_MOVE) op |= NSDragOperationMove;
    if (allowed_mask & DROP_EFFECT_LINK) op |= NSDragOperationLink;
    if (op == NSDragOperationNone) op = NSDragOperationCopy;
    return op;
}

static jint map_result(NSDragOperation op) {
    if (op & NSDragOperationCopy) return DROP_EFFECT_COPY;
    if (op & NSDragOperationMove) return DROP_EFFECT_MOVE;
    if (op & NSDragOperationLink) return DROP_EFFECT_LINK;
    return DROP_EFFECT_NONE;
}

// ── Outbound: host pump upcall ─────────────────────────────────────────────
//
// Lets the host breathe while a drag session owns the main thread. Two things
// conspire to freeze the window for the whole drag:
//
//  1. `nativeStartDrag` is entered from inside a Tao event callback (Compose
//     starts the session from `sendPointerEvent`), so tao's `in_callback` flag
//     stays set until it returns. Tao's `kCFRunLoopBeforeWaiting` observer is
//     the only thing that emits `MainEventsCleared` and flushes the queued
//     redraws, and it bails out on exactly that flag (`AppState::cleared` in
//     tao's `platform_impl/macos/app_state.rs`). So `TaoMainDispatcher` is never
//     drained and the render coroutine that lives on it never resumes.
//  2. AppKit tracks the drag *inside* `nextEventMatchingMask:`, so the
//     session-wait loop below is not a pump either — measured over a ~5 s drag,
//     its body ran exactly once, after the drop.
//
// The tick therefore has to come from something AppKit's tracking loop does run.
// A repeating CFRunLoopTimer in `kCFRunLoopCommonModes` is that: measured over
// the same drag it fired ~120×/s from `willBeginAtPoint` to `endedAtPoint`,
// including throughout a 2 s stretch with the cursor held perfectly still.
//
// The Windows backend fixes the same freeze by upcalling this same `DragPump`
// from `IDropSource::QueryContinueDrag` (see `windows/nucleus_tao_dnd.c`). Its
// known trade-off does not apply here: `QueryContinueDrag` only fires on input
// state changes, so a still cursor stalls animations over there, whereas the
// timer keeps ticking. `NSDraggingSource`'s `draggingSession:movedToPoint:` is
// the closer analogue of `QueryContinueDrag` — and inherits exactly that
// limitation (measured: 60 movement-driven callbacks against the timer's 586),
// which is why the timer drives the pump instead.
//
// No GlobalRef and no AttachCurrentThread, unlike Windows: the timer is created
// and invalidated inside this JNI frame and fires on this same (already
// attached) main thread, so the borrowed `pump` local ref and `env` stay valid
// for every callback.

// Pump cadence — ~8 ms, same figure as the Windows backend's
// MIN_DRAG_FRAME_INTERVAL_NANOS. It bounds how often the host is *offered* a
// tick, not the frame rate: the frames themselves are paced by the render
// thread's vsync wait, and CFRunLoopTimer coalesces rather than queues if a
// tick overruns.
static const CFTimeInterval kDragPumpTickSeconds = 1.0 / 120.0;

typedef struct NucleusDragPump {
    JNIEnv   *env;    /* borrowed, owned by the enclosing JNI frame */
    jobject   ref;    /* borrowed local ref, same */
    jmethodID method; /* DragPump.pump()V, or NULL once disabled */
} NucleusDragPump;

static void drag_pump_resolve(JNIEnv *env, jobject pump, NucleusDragPump *out) {
    out->env = env;
    out->ref = NULL;
    out->method = NULL;
    if (!pump) return;
    jclass cls = (*env)->GetObjectClass(env, pump);
    if (cls) {
        out->method = (*env)->GetMethodID(env, cls, "pump", "()V");
        (*env)->DeleteLocalRef(env, cls);
    }
    if (out->method) out->ref = pump;
    /* Optional: a failure here only costs the host its frames during the drag,
     * so keep the session going. */
    nucleus_jni_clear_exception(env);
}

/* CFRunLoopTimerCallBack. Fires on the main thread for as long as the timer is
 * scheduled, which is exactly the lifetime of the drag session. */
static void drag_pump_tick(CFRunLoopTimerRef timer, void *info) {
    (void)timer;
    NucleusDragPump *p = (NucleusDragPump *)info;
    if (!p || !p->ref || !p->method) return;
    JNIEnv *env = p->env;
    (*env)->CallVoidMethod(env, p->ref, p->method);
    if (nucleus_jni_clear_exception(env)) {
        /* Whatever broke (Metal layer, Skia recording) will break again on the
         * next tick, and we tick ~120×/s — latch the pump off so one failure
         * reports once instead of flooding logs. The drag degrades to the old
         * frozen-but-quiet behaviour and still completes normally. */
        p->method = NULL;
    }
}

/* Schedules [drag_pump_tick] on the current run loop for the session's
 * lifetime. `kCFRunLoopCommonModes` is what makes it fire from inside AppKit's
 * drag tracking, which runs in `NSEventTrackingRunLoopMode`. Returns NULL when
 * there is nothing to pump; the caller must invalidate a non-NULL timer before
 * its frame — which owns `p` — unwinds. */
static CFRunLoopTimerRef drag_pump_schedule(NucleusDragPump *p) {
    if (!p->ref || !p->method) return NULL;
    CFRunLoopTimerContext ctx = { 0, p, NULL, NULL, NULL };
    CFRunLoopTimerRef timer =
        CFRunLoopTimerCreate(NULL, CFAbsoluteTimeGetCurrent() + kDragPumpTickSeconds,
                             kDragPumpTickSeconds, 0, 0, drag_pump_tick, &ctx);
    if (timer) CFRunLoopAddTimer(CFRunLoopGetCurrent(), timer, kCFRunLoopCommonModes);
    return timer;
}

static void drag_pump_cancel(CFRunLoopTimerRef timer) {
    if (!timer) return;
    CFRunLoopTimerInvalidate(timer);
    CFRelease(timer);
}

// ── Outbound: drag image ───────────────────────────────────────────────────
//
// #1082: AppKit draws each NSDraggingItem's `contents` at its `draggingFrame`
// (view coordinates), and moves it along with the pointer from the drag
// event's location. So the frame must sit where the image should be *at the
// mouse-down*: the pointer, minus the hotspot. A frame at (0, 0) is the view's
// bottom-left corner, which is where the image used to fly in from.

/* Premultiplied ARGB ints (`0xAARRGGBB`, row-major) -> an NSImage of
 * width/scale x height/scale points backed by those device pixels, or nil. */
static NSImage *drag_image_from_argb(JNIEnv *env, jintArray argb, jint width, jint height,
                                     jfloat scale)
{
    if (!argb || width <= 0 || height <= 0) return nil;
    if ((*env)->GetArrayLength(env, argb) < (jsize)width * (jsize)height) return nil;
    size_t bytes = (size_t)width * (size_t)height * 4;
    NSMutableData *data = [NSMutableData dataWithLength:bytes];
    if (!data) return nil;
    (*env)->GetIntArrayRegion(env, argb, 0, width * height, (jint *)data.mutableBytes);
    if (nucleus_jni_clear_exception(env)) return nil;

    CGDataProviderRef provider = CGDataProviderCreateWithCFData((__bridge CFDataRef)data);
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    // A little-endian 32-bit 0xAARRGGBB int is B, G, R, A in memory.
    CGImageRef cg = (provider && space)
        ? CGImageCreate((size_t)width, (size_t)height, 8, 32, (size_t)width * 4, space,
                        kCGImageAlphaPremultipliedFirst | kCGBitmapByteOrder32Little,
                        provider, NULL, false, kCGRenderingIntentDefault)
        : NULL;
    if (space) CGColorSpaceRelease(space);
    if (provider) CGDataProviderRelease(provider);
    if (!cg) return nil;
    CGFloat s = scale > 0 ? (CGFloat)scale : 1.0;
    NSImage *image = [[NSImage alloc] initWithCGImage:cg size:NSMakeSize(width / s, height / s)];
    CGImageRelease(cg);
    return image;
}

/* The drag event's location in [view]'s coordinates. The latched mouse-down
 * may belong to another window (or none), so go through the screen. */
static NSPoint drag_origin_in_view(NSView *view, NSEvent *event) {
    NSPoint p = event.locationInWindow;
    NSWindow *window = view.window;
    if (event.window != window) {
        NSRect r = NSMakeRect(p.x, p.y, 0, 0);
        if (event.window) r = [event.window convertRectToScreen:r];
        if (window) r = [window convertRectFromScreen:r];
        p = r.origin;
    }
    return [view convertPoint:p fromView:nil];
}

/* A [size]-point frame placing [hot] (points from the image's top-left) on
 * [origin], in [view]'s coordinates, flipped or not. */
static NSRect drag_frame_at(NSView *view, NSPoint origin, NSSize size, NSPoint hot) {
    CGFloat y = view.isFlipped ? origin.y - hot.y : origin.y - (size.height - hot.y);
    return NSMakeRect(origin.x - hot.x, y, size.width, size.height);
}

// ── JNI exports ────────────────────────────────────────────────────────────

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_8;
}

/*
 * nativeRegister(nsView, callback): retain a global ref on the callback,
 * swizzle the view's <NSDraggingDestination> methods, and register the
 * pasteboard types we accept. Returns 0 on success, negative on failure.
 */
JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoMacOsDndBridge_nativeRegister(
    JNIEnv *env, jclass cls, jlong nsView, jobject callback)
{
    (void)cls;
    if (!nsView || !callback) return -1;
    if (!ensure_callback_methods(env, callback)) return -2;

    NSView *view = (__bridge NSView *)(void *)(intptr_t)nsView;
    if (!view) return -3;

    jobject globalRef = (*env)->NewGlobalRef(env, callback);
    if (!globalRef) return -4;

    NucleusDndState *st = [[NucleusDndState alloc] init];
    st.callbackRef = globalRef;
    objc_setAssociatedObject(view, kNucleusDndStateKey, st, OBJC_ASSOCIATION_RETAIN_NONATOMIC);

    install_dragging_destination_overrides(view);

    NSArray *types = @[NSPasteboardTypeFileURL,
                       NSPasteboardTypeString,
                       NSPasteboardTypeURL];
    [view registerForDraggedTypes:types];

    ensure_mouse_monitor();
    return 0;
}

/*
 * nativeRevoke(nsView): unregister pasteboard types and drop the per-view
 * Java callback ref. The swizzled methods stay on the view's class — they
 * fast-path on a missing state and become inert.
 */
JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoMacOsDndBridge_nativeRevoke(
    JNIEnv *env, jclass cls, jlong nsView)
{
    (void)env; (void)cls;
    if (!nsView) return -1;
    NSView *view = (__bridge NSView *)(void *)(intptr_t)nsView;
    if (!view) return -2;
    [view unregisterDraggedTypes];
    objc_setAssociatedObject(view, kNucleusDndStateKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    return 0;
}

/*
 * nativeStartDrag(nsView, files, text, allowedEffects, iconArgb, iconWidth,
 * iconHeight, iconScale, iconHotX, iconHotY, pump): synchronously runs an
 * outbound drag session. Returns the negotiated drop effect or 0 if cancelled.
 *
 * Must be called on the macOS main thread (= Tao event-loop thread). Pumps
 * AppKit events while the drag is in flight so the call appears blocking from
 * Kotlin's perspective — matches the Win32 `DoDragDrop` contract — and ticks
 * `pump` off a run-loop timer so the host keeps drawing (see NucleusDragPump).
 *
 * `iconArgb` is the Compose drag decoration (premultiplied ARGB device pixels);
 * NULL falls back to the files' Finder icons. See "Outbound: drag image".
 */
JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoMacOsDndBridge_nativeStartDrag(
    JNIEnv *env, jclass cls, jlong nsView, jobjectArray files, jstring text, jint allowedEffects,
    jintArray iconArgb, jint iconWidth, jint iconHeight, jfloat iconScale, jint iconHotX,
    jint iconHotY, jobject pump)
{
    (void)cls;
    if (!nsView) return DROP_EFFECT_NONE;
    NSView *view = (__bridge NSView *)(void *)(intptr_t)nsView;
    if (!view) return DROP_EFFECT_NONE;

    @autoreleasepool {
        // beginDraggingSessionWithItems: needs an event of type LeftMouseDown
        // or LeftMouseDragged. Prefer the latched mouseDown captured by the
        // global monitor; fall back to NSApp.currentEvent if none seen yet.
        NSEvent *event = nil;
        if (sMouseDownLock) {
            [sMouseDownLock lock];
            event = sLastMouseDownEvent;
            [sMouseDownLock unlock];
        }
        if (!event) event = [NSApp currentEvent];
        if (!event) return DROP_EFFECT_NONE;

        NSPoint origin = drag_origin_in_view(view, event);
        CGFloat scale = iconScale > 0 ? (CGFloat)iconScale : 1.0;
        NSImage *decoration = drag_image_from_argb(env, iconArgb, iconWidth, iconHeight, iconScale);
        NSRect decorationFrame = decoration
            ? drag_frame_at(view, origin, decoration.size,
                            NSMakePoint(iconHotX / scale, iconHotY / scale))
            : NSZeroRect;

        NSMutableArray<NSDraggingItem *> *items = [NSMutableArray array];

        // ── Files → one NSDraggingItem per URL ─────────────────────────────
        if (files) {
            jsize n = (*env)->GetArrayLength(env, files);
            for (jsize i = 0; i < n; ++i) {
                jstring js = (jstring)(*env)->GetObjectArrayElement(env, files, i);
                if (!js) continue;
                NSString *path = ns_string(env, js);
                (*env)->DeleteLocalRef(env, js);
                if (path.length == 0) continue;
                NSURL *url = [NSURL fileURLWithPath:path];
                if (!url) continue;
                NSDraggingItem *item = [[NSDraggingItem alloc] initWithPasteboardWriter:url];
                if (decoration) {
                    // One decoration for the whole drag: the first item shows
                    // it, the rest ride along invisibly under it.
                    [item setDraggingFrame:decorationFrame contents:(items.count == 0 ? decoration : nil)];
                } else {
                    // No decoration: the file's Finder icon, centred on the pointer.
                    NSImage *icon = [[NSWorkspace sharedWorkspace] iconForFile:path];
                    NSSize size = icon ? icon.size : NSMakeSize(32, 32);
                    NSRect frame = drag_frame_at(view, origin, size,
                                                 NSMakePoint(size.width / 2, size.height / 2));
                    [item setDraggingFrame:frame contents:icon];
                }
                [items addObject:item];
            }
        }

        // ── Text → single NSDraggingItem ──────────────────────────────────
        NSString *str = ns_string(env, text);
        if (str.length > 0) {
            NSDraggingItem *item = [[NSDraggingItem alloc] initWithPasteboardWriter:str];
            if (decoration) {
                [item setDraggingFrame:decorationFrame contents:(items.count == 0 ? decoration : nil)];
            } else {
                NSSize size = NSMakeSize(200, 24);
                [item setDraggingFrame:drag_frame_at(view, origin, size, NSMakePoint(0, size.height / 2))
                              contents:nil];
            }
            [items addObject:item];
        }

        if (items.count == 0) return DROP_EFFECT_NONE;

        NucleusDraggingSource *source = [[NucleusDraggingSource alloc] init];
        source->_allowed = map_allowed(allowedEffects);
        source->_resultOperation = NSDragOperationNone;
        source->_done = NO;

        NucleusDragPump pumpUpcall;
        drag_pump_resolve(env, pump, &pumpUpcall);

        NSDraggingSession *session __unused = [view beginDraggingSessionWithItems:items
                                                                            event:event
                                                                           source:source];

        // Keep the host drawing for the duration of the session. Dispatching
        // AppKit events below is not enough on its own — tao's own tick is
        // suppressed the whole time. See NucleusDragPump.
        CFRunLoopTimerRef pumpTimer = drag_pump_schedule(&pumpUpcall);

        // Wait for the session to end. We're on the main thread so simply
        // sleeping would freeze the UI; going through the run loop lets AppKit
        // track the drag (which it does inside this very call) and keeps the
        // pump timer above firing. Mirrors what Win32 DoDragDrop does
        // internally with its modal message loop.
        while (!source->_done) {
            @autoreleasepool {
                NSEvent *ev = [NSApp nextEventMatchingMask:NSEventMaskAny
                                                 untilDate:[NSDate dateWithTimeIntervalSinceNow:0.05]
                                                    inMode:NSDefaultRunLoopMode
                                                   dequeue:YES];
                if (ev) [NSApp sendEvent:ev];
            }
        }
        drag_pump_cancel(pumpTimer);
        return map_result(source->_resultOperation);
    }
}
