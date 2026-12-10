#include "webview_internal.h"
#include <os/lock.h>
#include "../jni/nucleus_webview_jni.h"

/* ── Registry ─────────────────────────────────────────────────────────── */

static NSMutableDictionary<NSNumber *, NucleusWebView *> *g_views;
static os_unfair_lock g_views_lock = OS_UNFAIR_LOCK_INIT;
static jlong g_next_handle = 1;

NucleusWebView *webview_lookup(jlong handle) {
    if (handle == 0) return nil;
    os_unfair_lock_lock(&g_views_lock);
    NucleusWebView *view = g_views[@(handle)];
    os_unfair_lock_unlock(&g_views_lock);
    return view;
}

static NucleusWebView *webview_unregister(jlong handle) {
    os_unfair_lock_lock(&g_views_lock);
    NucleusWebView *view = g_views[@(handle)];
    [g_views removeObjectForKey:@(handle)];
    os_unfair_lock_unlock(&g_views_lock);
    return view;
}

void webview_on_main(dispatch_block_t block) {
    if ([NSThread isMainThread]) {
        @autoreleasepool {
            block();
        }
    } else {
        // Blocks of the main queue may run without a pool of their own (Tao drives the loop).
        dispatch_async(dispatch_get_main_queue(), ^{
            @autoreleasepool {
                block();
            }
        });
    }
}

void webview_with_view(jlong handle, void (^work)(NucleusWebView *view), dispatch_block_t gone) {
    webview_on_main(^{
        NucleusWebView *view = webview_lookup(handle);
        if (view != nil && view.webView != nil) {
            work(view);
        } else if (gone != NULL) {
            gone();
        }
    });
}

/* ── Script messages ──────────────────────────────────────────────────── */

/*
 * WKUserContentController retains its handlers: a view registered as its own handler kept
 * itself (and its WKWebView) alive. The handler holds the view weakly instead.
 */
@interface NucleusScriptHandler : NSObject <WKScriptMessageHandler>
@property (nonatomic, weak) NucleusWebView *owner;
@end

@implementation NucleusScriptHandler

- (void)userContentController:(WKUserContentController *)controller didReceiveScriptMessage:(WKScriptMessage *)message {
    (void)controller;
    @autoreleasepool {
        NucleusWebView *owner = self.owner;
        if (owner == nil || owner.webView == nil) return;
        id body = message.body;
        NSString *payload = nil;
        if ([body isKindOfClass:[NSString class]]) {
            payload = body;
        } else if (body != nil && [NSJSONSerialization isValidJSONObject:@[ body ]]) {
            NSData *data = [NSJSONSerialization dataWithJSONObject:body options:NSJSONWritingFragmentsAllowed error:nil];
            if (data != nil) payload = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
        }
        if (payload != nil) webview_call_ipc(owner.handle, payload);
    }
}

@end

/* ── Edit shortcuts ───────────────────────────────────────────────────── */

/*
 * A Mac app's Edit menu owns ⌘X / ⌘C / ⌘V / ⌘A / ⌘Z and sends them to the first responder.
 * Nucleus's Edit menu has no key equivalents (Compose handles those keys itself), so in a plain
 * WKWebView they went unhandled and beeped (ComposeNativeWebview#68). While the page has the
 * keyboard, the view sends them down the responder chain itself.
 */
@interface NucleusWKWebView : WKWebView
@end

@implementation NucleusWKWebView

- (BOOL)hasKeyboard {
    NSResponder *responder = self.window.firstResponder;
    return [responder isKindOfClass:[NSView class]] && [(NSView *)responder isDescendantOf:self];
}

- (BOOL)performKeyEquivalent:(NSEvent *)event {
    if (event.type == NSEventTypeKeyDown && [self hasKeyboard]) {
        NSEventModifierFlags mods = event.modifierFlags & (NSEventModifierFlagCommand | NSEventModifierFlagShift |
                                                            NSEventModifierFlagOption | NSEventModifierFlagControl);
        NSString *key = event.charactersIgnoringModifiers.lowercaseString;
        SEL action = NULL;
        if (mods == NSEventModifierFlagCommand) {
            if ([key isEqualToString:@"x"]) action = @selector(cut:);
            else if ([key isEqualToString:@"c"]) action = @selector(copy:);
            else if ([key isEqualToString:@"v"]) action = @selector(paste:);
            else if ([key isEqualToString:@"a"]) action = @selector(selectAll:);
            else if ([key isEqualToString:@"z"]) action = @selector(undo:);
        } else if (mods == (NSEventModifierFlagCommand | NSEventModifierFlagShift) && [key isEqualToString:@"z"]) {
            action = @selector(redo:);
        }
        if (action != NULL && [NSApp sendAction:action to:nil from:self]) return YES;
    }
    return [super performKeyEquivalent:event];
}

@end

/* ── View ─────────────────────────────────────────────────────────────── */

static void *const kKvoContext = (void *)&kKvoContext;

static NSArray<NSString *> *observedKeys(void) {
    return @[ @"loading", @"URL", @"title", @"canGoBack", @"canGoForward" ];
}

/* A navigation WebKit never reports on (a same-document one) must not leave loading set. */
static const int64_t kPendingLoadTimeoutNs = 10LL * NSEC_PER_SEC;

@implementation NucleusWebView {
    WKWebView *_webView;
    WKNavigation *_pendingNavigation;
    NSURL *_pendingUrl;
    NSUInteger _loadGeneration;
}

- (instancetype)initWithHandle:(jlong)handle webView:(WKWebView *)webView {
    if ((self = [super init])) {
        _handle = handle;
        _webView = webView;
        for (NSString *key in observedKeys()) {
            [webView addObserver:self forKeyPath:key options:0 context:kKvoContext];
        }
        [self refreshCache];
    }
    return self;
}

- (WKWebView *)webView {
    return _webView;
}

- (void)refreshCache {
    @autoreleasepool {
        WKWebView *wv = _webView;
        self.cachedUrl = wv.URL.absoluteString;
        self.cachedTitle = wv.title;
        self.cachedLoading = wv.loading;
        self.cachedCanGoBack = wv.canGoBack;
        self.cachedCanGoForward = wv.canGoForward;
    }
}

- (void)observeValueForKeyPath:(NSString *)keyPath
                      ofObject:(id)object
                        change:(NSDictionary<NSKeyValueChangeKey, id> *)change
                       context:(void *)context {
    if (context != kKvoContext) {
        [super observeValueForKeyPath:keyPath ofObject:object change:change context:context];
        return;
    }
    if (object == _webView) [self refreshCache];
}

- (BOOL)isLoading {
    return self.pendingLoad || self.cachedLoading;
}

- (void)startNavigation:(WKNavigation * (^)(WKWebView *webView))load {
    WKWebView *wv = _webView;
    if (wv == nil) return;
    // Loading first: WebKit publishes the new URL from inside the call below.
    self.pendingLoad = YES;
    NSUInteger generation = ++_loadGeneration;
    _pendingNavigation = nil;
    WKNavigation *navigation = load(wv);
    if (generation != _loadGeneration) return; // a listener started another one meanwhile
    _pendingNavigation = navigation;
    _pendingUrl = wv.URL;
    if (navigation == nil) {
        // Nothing to load (no history entry, a refused URL): WebKit will not report anything.
        self.pendingLoad = NO;
        return;
    }
    __weak NucleusWebView *weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, kPendingLoadTimeoutNs), dispatch_get_main_queue(), ^{
        @autoreleasepool {
            NucleusWebView *strongSelf = weakSelf;
            if (strongSelf != nil) [strongSelf expirePendingLoad:generation];
        }
    });
}

- (void)expirePendingLoad:(NSUInteger)generation {
    if (generation != _loadGeneration || !self.pendingLoad) return;
    [self settleNavigation:_pendingNavigation];
}

/*
 * A main-frame load that failed, for errorsForCurrentRequest (ComposeNativeWebview#69). A load
 * cancelled because another one replaced it, or refused by a navigation listener, is no error.
 */
- (void)reportLoadError:(NSError *)error {
    if ([error.domain isEqualToString:NSURLErrorDomain] && error.code == NSURLErrorCancelled) return;
    if ([error.domain isEqualToString:@"WebKitErrorDomain"] && error.code == 102) return; // interrupted by policy
    webview_call_load_error(_handle, self.completedNavigations, error.code, error.localizedDescription);
}

/* WebKit reported on [navigation]: once it is ours, WKWebView.loading tells the truth again. */
- (void)settleNavigation:(WKNavigation *)navigation {
    if (navigation == nil || navigation != _pendingNavigation) return;
    _pendingNavigation = nil;
    _pendingUrl = nil;
    [self refreshCache];
    self.pendingLoad = NO;
}

- (void)stopNavigation {
    _loadGeneration++;
    _pendingNavigation = nil;
    _pendingUrl = nil;
    self.pendingLoad = NO;
    [_webView stopLoading];
    [self refreshCache];
}

/* Main thread. Detaches every delegate; the WKWebView itself goes with its last reference. */
- (void)teardown {
    WKWebView *wv = _webView;
    if (wv == nil) return;
    _webView = nil;
    _loadGeneration++;
    _pendingNavigation = nil;
    _pendingUrl = nil;
    self.pendingLoad = NO;
    self.cachedLoading = NO;
    for (NSString *key in observedKeys()) {
        [wv removeObserver:self forKeyPath:key context:kKvoContext];
    }
    wv.navigationDelegate = nil;
    [wv.configuration.userContentController removeAllScriptMessageHandlers];
    [wv.configuration.userContentController removeAllUserScripts];
    [wv stopLoading];
    // Not removed from its superview here: NativeView does that, then drops the reference
    // nativeGetNsView handed out. Removing it first freed the view the host still pointed at.
}

/* ── WKNavigationDelegate ── */

- (void)webView:(WKWebView *)webView
    decidePolicyForNavigationAction:(WKNavigationAction *)action
                    decisionHandler:(void (^)(WKNavigationActionPolicy))decisionHandler {
    // A listener may release this view; keep it alive until the decision is made.
    NucleusWebView *keep = self;
    NSURL *url = action.request.URL;
    NSString *scheme = url.scheme.lowercaseString;
    BOOL mainFrame = action.targetFrame == nil || action.targetFrame.isMainFrame;
    if (!mainFrame || url == nil || [scheme isEqualToString:@"about"] || [scheme isEqualToString:@"data"] ||
        [scheme isEqualToString:@"blob"]) {
        decisionHandler(WKNavigationActionPolicyAllow);
        return;
    }
    NSUInteger generation = _loadGeneration;
    BOOL allow = webview_call_navigate(_handle, url.absoluteString);
    if (allow && keep.webView == webView) {
        decisionHandler(WKNavigationActionPolicyAllow);
        return;
    }
    // Refused (or the view was released meanwhile): a navigation we started is over, unless a
    // listener started another one in its place.
    if (generation == _loadGeneration && _pendingNavigation != nil && [_pendingUrl isEqual:url]) {
        [self settleNavigation:_pendingNavigation];
    }
    decisionHandler(WKNavigationActionPolicyCancel);
}

- (void)webView:(WKWebView *)webView didStartProvisionalNavigation:(WKNavigation *)navigation {
    (void)webView;
    [self settleNavigation:navigation];
}

- (void)webView:(WKWebView *)webView didCommitNavigation:(WKNavigation *)navigation {
    (void)webView;
    [self settleNavigation:navigation];
}

- (void)webView:(WKWebView *)webView didFinishNavigation:(WKNavigation *)navigation {
    self.completedNavigations += 1;
    (void)webView;
    [self settleNavigation:navigation];
    [self refreshCache];
}

- (void)webView:(WKWebView *)webView didFailNavigation:(WKNavigation *)navigation withError:(NSError *)error {
    self.completedNavigations += 1;
    (void)webView;
    [self reportLoadError:error];
    [self settleNavigation:navigation];
    [self refreshCache];
}

- (void)webView:(WKWebView *)webView
    didFailProvisionalNavigation:(WKNavigation *)navigation
                       withError:(NSError *)error {
    self.completedNavigations += 1;
    (void)webView;
    [self reportLoadError:error];
    [self settleNavigation:navigation];
    [self refreshCache];
}

- (void)webViewWebContentProcessDidTerminate:(WKWebView *)webView {
    (void)webView;
    [self settleNavigation:_pendingNavigation];
    [self refreshCache];
}

@end

/* ── Creation / release ───────────────────────────────────────────────── */

static WKUserScript *userScript(NSString *source, BOOL mainFrameOnly) {
    return [[WKUserScript alloc] initWithSource:source
                                  injectionTime:WKUserScriptInjectionTimeAtDocumentStart
                               forMainFrameOnly:mainFrameOnly];
}

/* `window.ipc.postMessage`, the transport of the JS bridge on every desktop backend. */
static NSString *const kIpcShim =
    @"if (typeof window.ipc === 'undefined') {"
     "  window.ipc = {"
     "    postMessage: function (message) {"
     "      window.webkit.messageHandlers.ipc.postMessage("
     "        typeof message === 'string' ? message : JSON.stringify(message));"
     "    }"
     "  };"
     "}";

static WKWebsiteDataStore *dataStore(JNIEnv *env, jstring storeId, jboolean incognito) {
    if (incognito) return [WKWebsiteDataStore nonPersistentDataStore];
    NSString *identifier = webview_ns_string(env, storeId);
    if (identifier.length > 0) {
        if (@available(macOS 14.0, *)) {
            NSUUID *uuid = [[NSUUID alloc] initWithUUIDString:identifier];
            if (uuid != nil) return [WKWebsiteDataStore dataStoreForIdentifier:uuid];
        }
    }
    return [WKWebsiteDataStore defaultDataStore];
}

static NSColor *colorFromArgb(jint argb) {
    uint32_t c = (uint32_t)argb;
    return [NSColor colorWithSRGBRed:((c >> 16) & 0xFF) / 255.0
                               green:((c >> 8) & 0xFF) / 255.0
                                blue:(c & 0xFF) / 255.0
                               alpha:((c >> 24) & 0xFF) / 255.0];
}

/* Main thread (composition). Returns 0 when no view can be made. */
JNIEXPORT jlong JNICALL Java_dev_nucleusframework_webview_web_macos_WebKitMacOsBridge_nativeCreate(
    JNIEnv *env,
    jclass clazz,
    jstring userAgent,
    jstring dataStoreId,
    jstring initScript,
    jstring jsBridgeScript,
    jboolean incognito,
    jboolean enableDevtools,
    jboolean javascriptEnabled,
    jdouble zoomLevel,
    jboolean transparent,
    jint backgroundArgb) {
    (void)clazz;
    if (![NSThread isMainThread]) return 0;
    @autoreleasepool {
        WKWebViewConfiguration *config = [[WKWebViewConfiguration alloc] init];
        config.websiteDataStore = dataStore(env, dataStoreId, incognito);
        config.defaultWebpagePreferences.allowsContentJavaScript = javascriptEnabled ? YES : NO;

        WKUserContentController *content = [[WKUserContentController alloc] init];
        [content addUserScript:userScript(kIpcShim, NO)];
        NSString *bridge = webview_ns_string(env, jsBridgeScript);
        if (bridge.length > 0) [content addUserScript:userScript(bridge, NO)];
        NSString *init = webview_ns_string(env, initScript);
        if (init.length > 0) [content addUserScript:userScript(init, YES)];
        NucleusScriptHandler *handler = [[NucleusScriptHandler alloc] init];
        [content addScriptMessageHandler:handler name:@"ipc"];
        config.userContentController = content;

        WKWebView *webView = [[NucleusWKWebView alloc] initWithFrame:NSZeroRect configuration:config];
        if (webView == nil) return 0;
        webView.allowsBackForwardNavigationGestures = YES;
        NSString *ua = webview_ns_string(env, userAgent);
        if (ua.length > 0) webView.customUserAgent = ua;
        if (zoomLevel > 0.0) webView.pageZoom = zoomLevel;
        if (@available(macOS 13.3, *)) webView.inspectable = enableDevtools ? YES : NO;

        // WKWebView paints white until a page draws. Any other background (or none) means
        // not drawing it and showing the layer's colour instead.
        NSColor *background = transparent ? [NSColor clearColor] : colorFromArgb(backgroundArgb);
        BOOL white = !transparent && (uint32_t)backgroundArgb == 0xFFFFFFFFu;
        if (!white) {
            @try {
                [webView setValue:@NO forKey:@"drawsBackground"];
            } @catch (NSException *ignored) {
                (void)ignored;
            }
            webView.wantsLayer = YES;
            webView.layer.backgroundColor = background.CGColor;
        }
        if (@available(macOS 12.0, *)) webView.underPageBackgroundColor = background;

        os_unfair_lock_lock(&g_views_lock);
        if (g_views == nil) g_views = [NSMutableDictionary dictionary];
        jlong handle = g_next_handle++;
        os_unfair_lock_unlock(&g_views_lock);

        NucleusWebView *view = [[NucleusWebView alloc] initWithHandle:handle webView:webView];
        handler.owner = view;
        webView.navigationDelegate = view;

        os_unfair_lock_lock(&g_views_lock);
        g_views[@(handle)] = view;
        os_unfair_lock_unlock(&g_views_lock);
        return handle;
    }
}

/*
 * The WKWebView as an `NSView*` with a reference of its own (+1), for NativeView. It is
 * dropped by nativeReleaseNsView once NativeView has detached the view, which may come after
 * nativeRelease: the host still removes the view from its superview then.
 */
JNIEXPORT jlong JNICALL Java_dev_nucleusframework_webview_web_macos_WebKitMacOsBridge_nativeRetainNsView(
    JNIEnv *env,
    jclass clazz,
    jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        if (![NSThread isMainThread]) return 0;
        WKWebView *webView = webview_lookup(handle).webView;
        if (webView == nil) return 0;
        return (jlong)(uintptr_t)CFBridgingRetain(webView);
    }
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_macos_WebKitMacOsBridge_nativeReleaseNsView(
    JNIEnv *env,
    jclass clazz,
    jlong nsView) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        if (nsView == 0) return;
        webview_on_main(^{
            CFRelease((CFTypeRef)(uintptr_t)nsView);
        });
    }
}

/* Any thread. Calls on [handle] find nothing from here on; WebKit is let go on the main thread. */
JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_macos_WebKitMacOsBridge_nativeRelease(
    JNIEnv *env,
    jclass clazz,
    jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        NucleusWebView *view = webview_unregister(handle);
        if (view == nil) return;
        webview_on_main(^{
            [view teardown];
        });
    }
}
