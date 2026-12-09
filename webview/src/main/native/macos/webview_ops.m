#include "webview_internal.h"
#include <math.h>
#include "../jni/nucleus_webview_jni.h"

#define BRIDGE(name) Java_dev_nucleusframework_webview_web_macos_WebKitMacOsBridge_##name

/* ── State (any thread: cached on the main thread) ───────────────────── */

JNIEXPORT jboolean JNICALL BRIDGE(nativeIsLoading)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        return [webview_lookup(handle) isLoading] ? JNI_TRUE : JNI_FALSE;
    }
}

JNIEXPORT jlong JNICALL BRIDGE(nativeCompletedNavigations)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        NucleusWebView *view = webview_lookup(handle);
        return view != nil ? (jlong)view.completedNavigations : -1;
    }
}

JNIEXPORT jstring JNICALL BRIDGE(nativeCurrentUrl)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    @autoreleasepool {
        return webview_j_string(env, webview_lookup(handle).cachedUrl);
    }
}

JNIEXPORT jstring JNICALL BRIDGE(nativeGetTitle)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    @autoreleasepool {
        NSString *title = webview_lookup(handle).cachedTitle;
        return title.length > 0 ? webview_j_string(env, title) : NULL;
    }
}

JNIEXPORT jboolean JNICALL BRIDGE(nativeCanGoBack)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        return webview_lookup(handle).cachedCanGoBack ? JNI_TRUE : JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL BRIDGE(nativeCanGoForward)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        return webview_lookup(handle).cachedCanGoForward ? JNI_TRUE : JNI_FALSE;
    }
}

/* ── Navigation ───────────────────────────────────────────────────────── */

/*
 * NSURL refuses characters a URL may not hold (`data:text/html,<title>…`); browsers encode
 * them, so do the same instead of dropping the navigation.
 */
static NSURL *parseUrl(NSString *s) {
    if (s.length == 0) return nil;
    if (@available(macOS 14.0, *)) return [NSURL URLWithString:s encodingInvalidCharacters:YES];
    NSURL *url = [NSURL URLWithString:s];
    if (url != nil) return url;
    NSMutableCharacterSet *allowed = [[NSCharacterSet URLFragmentAllowedCharacterSet] mutableCopy];
    [allowed addCharactersInString:@"#%"];
    return [NSURL URLWithString:[s stringByAddingPercentEncodingWithAllowedCharacters:allowed]];
}

JNIEXPORT void JNICALL BRIDGE(nativeLoadUrl)(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jstring url,
    jobjectArray headerNames,
    jobjectArray headerValues) {
    (void)clazz;
    @autoreleasepool {
        NSURL *nsurl = parseUrl(webview_ns_string(env, url));
        if (nsurl == nil) return;
        NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:nsurl];
        if (headerNames != NULL && headerValues != NULL) {
            jsize count = MIN((*env)->GetArrayLength(env, headerNames), (*env)->GetArrayLength(env, headerValues));
            for (jsize i = 0; i < count; i++) {
                jstring jn = (jstring)(*env)->GetObjectArrayElement(env, headerNames, i);
                jstring jv = (jstring)(*env)->GetObjectArrayElement(env, headerValues, i);
                NSString *n = webview_ns_string(env, jn);
                NSString *v = webview_ns_string(env, jv);
                if (n.length > 0 && v != nil) [request setValue:v forHTTPHeaderField:n];
                if (jn != NULL) (*env)->DeleteLocalRef(env, jn);
                if (jv != NULL) (*env)->DeleteLocalRef(env, jv);
            }
        }
        webview_with_view(handle, ^(NucleusWebView *view) {
            [view startNavigation:^WKNavigation *(WKWebView *webView) {
                return [webView loadRequest:request];
            }];
        }, NULL);
    }
}

/* [s] with every unpaired surrogate replaced by U+FFFD, so it converts to UTF-8. */
static NSString *wellFormed(NSString *s) {
    NSUInteger length = s.length;
    unichar *units = malloc(length * sizeof(unichar) + 1);
    if (units == NULL) return s;
    [s getCharacters:units range:NSMakeRange(0, length)];
    BOOL changed = NO;
    for (NSUInteger i = 0; i < length; i++) {
        unichar c = units[i];
        if (CFStringIsSurrogateHighCharacter(c) && i + 1 < length && CFStringIsSurrogateLowCharacter(units[i + 1])) {
            i++;
        } else if (CFStringIsSurrogateHighCharacter(c) || CFStringIsSurrogateLowCharacter(c)) {
            units[i] = 0xFFFD;
            changed = YES;
        }
    }
    if (!changed) {
        free(units);
        return s;
    }
    return [[NSString alloc] initWithCharactersNoCopy:units length:length freeWhenDone:YES];
}

JNIEXPORT void JNICALL BRIDGE(nativeLoadHtml)(JNIEnv *env, jclass clazz, jlong handle, jstring html, jstring baseUrl) {
    (void)clazz;
    @autoreleasepool {
        NSString *content = webview_ns_string(env, html);
        if (content == nil) return;
        NSURL *base = parseUrl(webview_ns_string(env, baseUrl));
        webview_with_view(handle, ^(NucleusWebView *view) {
            [view startNavigation:^WKNavigation *(WKWebView *webView) {
                // Not loadHTMLString: it converts to UTF-8 and loads nothing at all when the page holds
            // a lone surrogate. That unit becomes U+FFFD instead, as a browser decodes it.
            NSData *data = [wellFormed(content) dataUsingEncoding:NSUTF8StringEncoding];
            return [webView loadData:data ?: [NSData data]
                            MIMEType:@"text/html"
               characterEncodingName:@"utf-8"
                             baseURL:base ?: [NSURL URLWithString:@"about:blank"]];
            }];
        }, NULL);
    }
}

JNIEXPORT void JNICALL BRIDGE(nativeGoBack)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        webview_with_view(handle, ^(NucleusWebView *view) {
            if (!view.webView.canGoBack) return;
            [view startNavigation:^WKNavigation *(WKWebView *webView) {
                return [webView goBack];
            }];
        }, NULL);
    }
}

JNIEXPORT void JNICALL BRIDGE(nativeGoForward)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        webview_with_view(handle, ^(NucleusWebView *view) {
            if (!view.webView.canGoForward) return;
            [view startNavigation:^WKNavigation *(WKWebView *webView) {
                return [webView goForward];
            }];
        }, NULL);
    }
}

JNIEXPORT void JNICALL BRIDGE(nativeReload)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        webview_with_view(handle, ^(NucleusWebView *view) {
            [view startNavigation:^WKNavigation *(WKWebView *webView) {
                return [webView reload];
            }];
        }, NULL);
    }
}

JNIEXPORT void JNICALL BRIDGE(nativeStopLoading)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        webview_with_view(handle, ^(NucleusWebView *view) {
            [view stopNavigation];
        }, NULL);
    }
}

JNIEXPORT void JNICALL BRIDGE(nativeSetZoomLevel)(JNIEnv *env, jclass clazz, jlong handle, jdouble zoom) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        if (!(zoom > 0.0)) return;
        webview_with_view(handle, ^(NucleusWebView *view) {
            view.webView.pageZoom = zoom;
        }, NULL);
    }
}

JNIEXPORT void JNICALL BRIDGE(nativeFocus)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        webview_with_view(handle, ^(NucleusWebView *view) {
            [view.webView.window makeFirstResponder:view.webView];
        }, NULL);
    }
}

/* WebKit has no public call that opens the Web Inspector: make the view inspectable. */
JNIEXPORT void JNICALL BRIDGE(nativeSetInspectable)(JNIEnv *env, jclass clazz, jlong handle, jboolean inspectable) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        webview_with_view(handle, ^(NucleusWebView *view) {
            if (@available(macOS 13.3, *)) view.webView.inspectable = inspectable ? YES : NO;
        }, NULL);
    }
}

/* ── Scripts ──────────────────────────────────────────────────────────── */

/* A script result as JSON, the form WebView2 answers with. */
static NSString *jsonOf(id value) {
    if (value == nil || value == [NSNull null]) return @"null";
    if ([value isKindOfClass:[NSString class]]) return webview_json_string(value);
    if ([value isKindOfClass:[NSNumber class]]) {
        if (CFGetTypeID((__bridge CFTypeRef)value) == CFBooleanGetTypeID()) {
            return [value boolValue] ? @"true" : @"false";
        }
        double d = [value doubleValue];
        if (!isfinite(d)) return @"null";
        if (d == trunc(d) && fabs(d) < 9007199254740992.0) return [NSString stringWithFormat:@"%lld", (long long)d];
        return [NSString stringWithFormat:@"%.17g", d];
    }
    if ([value isKindOfClass:[NSArray class]]) {
        NSMutableArray<NSString *> *items = [NSMutableArray array];
        for (id item in (NSArray *)value) [items addObject:jsonOf(item)];
        return [NSString stringWithFormat:@"[%@]", [items componentsJoinedByString:@","]];
    }
    if ([value isKindOfClass:[NSDictionary class]]) {
        NSMutableArray<NSString *> *items = [NSMutableArray array];
        [(NSDictionary *)value enumerateKeysAndObjectsUsingBlock:^(id key, id obj, BOOL *stop) {
            (void)stop;
            [items addObject:[NSString stringWithFormat:@"%@:%@", webview_json_string([key description]), jsonOf(obj)]];
        }];
        return [NSString stringWithFormat:@"{%@}", [items componentsJoinedByString:@","]];
    }
    if ([value isKindOfClass:[NSDate class]]) {
        NSISO8601DateFormatter *format = [[NSISO8601DateFormatter alloc] init];
        format.formatOptions = NSISO8601DateFormatWithInternetDateTime | NSISO8601DateFormatWithFractionalSeconds;
        return webview_json_string([format stringFromDate:value]);
    }
    return webview_json_string([value description]);
}

JNIEXPORT void JNICALL BRIDGE(nativeEvaluateJavaScript)(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jlong requestId,
    jstring script) {
    (void)clazz;
    @autoreleasepool {
        NSString *source = webview_ns_string(env, script);
        if (source == nil) {
            webview_call_js_result(handle, requestId, nil);
            return;
        }
        webview_with_view(handle, ^(NucleusWebView *view) {
            [view.webView evaluateJavaScript:source completionHandler:^(id result, NSError *error) {
                @autoreleasepool {
                    if (error == nil) {
                        webview_call_js_result(handle, requestId, jsonOf(result));
                    } else if ([error.domain isEqualToString:WKErrorDomain] &&
                               (error.code == WKErrorJavaScriptExceptionOccurred ||
                                error.code == WKErrorJavaScriptResultTypeIsUnsupported)) {
                        // A script that throws or yields undefined answers null, as on WebView2.
                        webview_call_js_result(handle, requestId, @"null");
                    } else {
                        webview_call_js_result(handle, requestId, nil);
                    }
                }
            }];
        }, ^{
            webview_call_js_result(handle, requestId, nil);
        });
    }
}

/* ── Cookies ──────────────────────────────────────────────────────────── */

static NSString *cookieJson(NSHTTPCookie *cookie) {
    long long expires = cookie.expiresDate != nil ? (long long)(cookie.expiresDate.timeIntervalSince1970 * 1000.0) : 0;
    NSString *sameSite = @"Lax";
    NSString *policy = cookie.sameSitePolicy;
    if ([policy isEqualToString:NSHTTPCookieSameSiteStrict]) {
        sameSite = @"Strict";
    } else if ([policy caseInsensitiveCompare:@"none"] == NSOrderedSame) {
        sameSite = @"None";
    }
    return [NSString stringWithFormat:@"{\"name\":%@,\"value\":%@,\"domain\":%@,\"path\":%@,\"secure\":%@,"
                                       "\"httpOnly\":%@,\"sessionOnly\":%@,\"expiresDate\":%lld,\"sameSite\":\"%@\"}",
                                      webview_json_string(cookie.name), webview_json_string(cookie.value),
                                      webview_json_string(cookie.domain ?: @""), webview_json_string(cookie.path ?: @"/"),
                                      cookie.isSecure ? @"true" : @"false", cookie.isHTTPOnly ? @"true" : @"false",
                                      cookie.isSessionOnly ? @"true" : @"false", expires, sameSite];
}

/* Whether a request to [url] would carry [cookie] (domain, path and secure rules). */
static BOOL cookieMatches(NSHTTPCookie *cookie, NSURL *url) {
    NSString *host = url.host.lowercaseString;
    if (host == nil) return NO;
    NSString *domain = cookie.domain.lowercaseString;
    if ([domain hasPrefix:@"."]) domain = [domain substringFromIndex:1];
    if (![host isEqualToString:domain] && ![host hasSuffix:[@"." stringByAppendingString:domain]]) return NO;
    NSString *path = url.path.length > 0 ? url.path : @"/";
    NSString *cookiePath = cookie.path.length > 0 ? cookie.path : @"/";
    if (![path hasPrefix:cookiePath]) return NO;
    if (path.length > cookiePath.length && ![cookiePath hasSuffix:@"/"] &&
        [path characterAtIndex:cookiePath.length] != '/') {
        return NO;
    }
    if (cookie.isSecure && ![url.scheme.lowercaseString isEqualToString:@"https"]) return NO;
    return YES;
}

static WKHTTPCookieStore *cookieStore(NucleusWebView *view) {
    return view.webView.configuration.websiteDataStore.httpCookieStore;
}

JNIEXPORT void JNICALL BRIDGE(nativeGetCookies)(JNIEnv *env, jclass clazz, jlong handle, jlong requestId, jstring url) {
    (void)clazz;
    @autoreleasepool {
        NSURL *nsurl = parseUrl(webview_ns_string(env, url));
        webview_with_view(handle, ^(NucleusWebView *view) {
            [cookieStore(view) getAllCookies:^(NSArray<NSHTTPCookie *> *cookies) {
                @autoreleasepool {
                    NSMutableArray<NSString *> *items = [NSMutableArray array];
                    for (NSHTTPCookie *cookie in cookies) {
                        if (nsurl == nil || cookieMatches(cookie, nsurl)) [items addObject:cookieJson(cookie)];
                    }
                    webview_call_cookies(handle, requestId, [NSString stringWithFormat:@"[%@]", [items componentsJoinedByString:@","]]);
                }
            }];
        }, ^{
            webview_call_cookies(handle, requestId, nil);
        });
    }
}

/* Answers "" once WebKit stored the cookie, null when it was refused. */
JNIEXPORT void JNICALL BRIDGE(nativeSetCookie)(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jlong requestId,
    jstring name,
    jstring value,
    jstring domain,
    jstring path,
    jboolean secure,
    jboolean httpOnly,
    jlong expiresMs,
    jstring sameSite) {
    (void)clazz;
    @autoreleasepool {
        NSMutableDictionary<NSHTTPCookiePropertyKey, id> *props = [NSMutableDictionary dictionary];
        props[NSHTTPCookieName] = webview_ns_string(env, name) ?: @"";
        props[NSHTTPCookieValue] = webview_ns_string(env, value) ?: @"";
        props[NSHTTPCookieDomain] = webview_ns_string(env, domain) ?: @"";
        NSString *cookiePath = webview_ns_string(env, path);
        props[NSHTTPCookiePath] = cookiePath.length > 0 ? cookiePath : @"/";
        if (secure) props[NSHTTPCookieSecure] = @"TRUE";
        if (httpOnly) props[@"HttpOnly"] = @"TRUE";
        if (expiresMs > 0) props[NSHTTPCookieExpires] = [NSDate dateWithTimeIntervalSince1970:(NSTimeInterval)expiresMs / 1000.0];
        NSString *policy = webview_ns_string(env, sameSite);
        if ([policy caseInsensitiveCompare:@"Strict"] == NSOrderedSame) {
            props[NSHTTPCookieSameSitePolicy] = NSHTTPCookieSameSiteStrict;
        } else if ([policy caseInsensitiveCompare:@"Lax"] == NSOrderedSame) {
            props[NSHTTPCookieSameSitePolicy] = NSHTTPCookieSameSiteLax;
        }
        NSHTTPCookie *cookie = [NSHTTPCookie cookieWithProperties:props];
        if (cookie == nil) {
            webview_call_cookies(handle, requestId, nil);
            return;
        }
        webview_with_view(handle, ^(NucleusWebView *view) {
            [cookieStore(view) setCookie:cookie completionHandler:^{
                @autoreleasepool {
                    webview_call_cookies(handle, requestId, @"");
                }
            }];
        }, ^{
            webview_call_cookies(handle, requestId, nil);
        });
    }
}

/* Removes the cookies [url] would carry, or every cookie of the store when [url] is null. */
JNIEXPORT void JNICALL BRIDGE(nativeRemoveCookies)(JNIEnv *env, jclass clazz, jlong handle, jlong requestId, jstring url) {
    (void)clazz;
    @autoreleasepool {
        NSURL *nsurl = url != NULL ? parseUrl(webview_ns_string(env, url)) : nil;
        BOOL all = url == NULL;
        if (!all && nsurl == nil) {
            webview_call_cookies(handle, requestId, nil);
            return;
        }
        webview_with_view(handle, ^(NucleusWebView *view) {
            WKHTTPCookieStore *store = cookieStore(view);
            [store getAllCookies:^(NSArray<NSHTTPCookie *> *cookies) {
                @autoreleasepool {
                    dispatch_group_t group = dispatch_group_create();
                    for (NSHTTPCookie *cookie in cookies) {
                        if (!all && !cookieMatches(cookie, nsurl)) continue;
                        dispatch_group_enter(group);
                        [store deleteCookie:cookie completionHandler:^{
                            dispatch_group_leave(group);
                        }];
                    }
                    dispatch_group_notify(group, dispatch_get_main_queue(), ^{
                        @autoreleasepool {
                            webview_call_cookies(handle, requestId, @"");
                        }
                    });
                }
            }];
        }, ^{
            webview_call_cookies(handle, requestId, nil);
        });
    }
}

/* ── Capture ──────────────────────────────────────────────────────────── */

/* A PNG of the view at its backing resolution, or null. */
JNIEXPORT void JNICALL BRIDGE(nativeCaptureScreenshot)(JNIEnv *env, jclass clazz, jlong handle, jlong requestId) {
    (void)env;
    (void)clazz;
    @autoreleasepool {
        webview_with_view(handle, ^(NucleusWebView *view) {
            WKWebView *webView = view.webView;
            if (NSIsEmptyRect(webView.bounds)) {
                webview_call_screenshot(handle, requestId, nil);
                return;
            }
            [webView takeSnapshotWithConfiguration:nil completionHandler:^(NSImage *image, NSError *error) {
                @autoreleasepool {
                    NSData *png = nil;
                    if (error == nil && image != nil) {
                        CGImageRef cg = [image CGImageForProposedRect:NULL context:nil hints:nil];
                        if (cg != NULL) {
                            NSBitmapImageRep *rep = [[NSBitmapImageRep alloc] initWithCGImage:cg];
                            png = [rep representationUsingType:NSBitmapImageFileTypePNG properties:@{}];
                        }
                    }
                    webview_call_screenshot(handle, requestId, png);
                }
            }];
        }, ^{
            webview_call_screenshot(handle, requestId, nil);
        });
    }
}
