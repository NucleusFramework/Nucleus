/*
 * WKWebView backend: shared declarations (not a public API).
 *
 *   webview_jni.m   JNI plumbing: strings (UTF-16 both ways), callbacks into Kotlin
 *   webview_view.m  one NucleusWebView per handle: creation, registry, delegates, release
 *   webview_ops.m   navigation, scripts, cookies, capture, state getters
 *
 * Threading: WebKit is only touched on the main thread. JNI entry points may be called from
 * any thread; they run their work through webview_on_main(). Getters read state the main
 * thread caches from KVO, so they never touch WebKit off the main thread.
 *
 * Handles are registry ids, never pointers: a call on a released handle finds nothing
 * instead of a freed object.
 */
#ifndef NUCLEUS_WEBVIEW_INTERNAL_H
#define NUCLEUS_WEBVIEW_INTERNAL_H

#import <Cocoa/Cocoa.h>
#import <WebKit/WebKit.h>
#include <jni.h>
#include <stdint.h>

@interface NucleusWebView : NSObject <WKNavigationDelegate>

@property (nonatomic, readonly) jlong handle;
/* Nil once released. Main thread only. */
@property (nonatomic, strong, readonly) WKWebView *webView;

/* State cached from KVO on the main thread, readable from any thread. */
@property (atomic, copy) NSString *cachedUrl;
@property (atomic, copy) NSString *cachedTitle;
@property (atomic) BOOL cachedLoading;
@property (atomic) BOOL cachedCanGoBack;
@property (atomic) BOOL cachedCanGoForward;
/* Navigations WebKit finished or failed, main-frame. */
@property (atomic) int64_t completedNavigations;

/*
 * Set when this side starts a navigation, before WebKit publishes its URL; cleared once WebKit
 * reports it (or refuses it). WKWebView.loading only turns on when the web process starts the
 * provisional load, so a poll in between saw "not loading, has a URL" and declared a page that
 * did not exist yet finished.
 */
@property (atomic) BOOL pendingLoad;

/* Runs [load] (a WebKit navigation call) with the loading state set first. Main thread. */
- (void)startNavigation:(WKNavigation * (^)(WKWebView *webView))load;

/* Stops the load in progress and forgets the one this side started. Main thread. */
- (void)stopNavigation;

- (BOOL)isLoading;

@end

/* ── webview_view.m ───────────────────────────────────────────────────── */

/* The view behind [handle], or nil once released. Any thread. */
NucleusWebView *webview_lookup(jlong handle);

/* Runs [block] on the main thread: inline when already there, queued in order otherwise. */
void webview_on_main(dispatch_block_t block);

/*
 * Runs [work] with the live view behind [handle] on the main thread, or [gone] (which may be
 * NULL) when there is none by then.
 */
void webview_with_view(jlong handle, void (^work)(NucleusWebView *view), dispatch_block_t gone);

/* ── webview_jni.m ────────────────────────────────────────────────────── */

JNIEnv *webview_env(void);
NSString *webview_ns_string(JNIEnv *env, jstring s);
jstring webview_j_string(JNIEnv *env, NSString *s);
/* [s] as a JSON string literal, every UTF-16 unit kept (lone surrogates included). */
NSString *webview_json_string(NSString *s);

BOOL webview_call_navigate(jlong handle, NSString *url);
void webview_call_ipc(jlong handle, NSString *message);
void webview_call_js_result(jlong handle, jlong requestId, NSString *json);
void webview_call_cookies(jlong handle, jlong requestId, NSString *json);
void webview_call_screenshot(jlong handle, jlong requestId, NSData *png);
void webview_call_load_error(jlong handle, int64_t navigation, NSInteger code, NSString *description);

#endif /* NUCLEUS_WEBVIEW_INTERNAL_H */
