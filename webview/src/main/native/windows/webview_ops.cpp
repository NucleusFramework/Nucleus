/*
 * Everything a live view does, each entry marshalled to the UI thread through webview_post.
 * Requests that answer (scripts, cookies, captures) carry the caller's request id both ways:
 * answers used to be matched to callers by arrival order per view, which handed a result to
 * the wrong caller as soon as two were in flight across a failure.
 */
#include "webview_internal.h"

#include <shlwapi.h>

using Microsoft::WRL::Callback;

/* ── Strings ─────────────────────────────────────────────────────────── */

/* JSON string escaping over UTF-16: surrogates pass through untouched. */
static void appendJsonString(std::wstring &out, const wchar_t *s) {
    out.push_back(L'"');
    for (const wchar_t *p = s ? s : L""; *p; ++p) {
        wchar_t c = *p;
        switch (c) {
            case L'"': out += L"\\\""; break;
            case L'\\': out += L"\\\\"; break;
            case L'\b': out += L"\\b"; break;
            case L'\f': out += L"\\f"; break;
            case L'\n': out += L"\\n"; break;
            case L'\r': out += L"\\r"; break;
            case L'\t': out += L"\\t"; break;
            default:
                if (c < 0x20) {
                    wchar_t buf[8];
                    swprintf(buf, 8, L"\\u%04x", static_cast<unsigned>(c));
                    out += buf;
                } else {
                    out.push_back(c);
                }
        }
    }
    out.push_back(L'"');
}

/* Percent-encodes UTF-8 for a data: URL body. */
static std::wstring percentEncode(const std::wstring &text) {
    std::string utf8;
    int n = WideCharToMultiByte(CP_UTF8, 0, text.data(), static_cast<int>(text.size()), nullptr, 0, nullptr, nullptr);
    if (n > 0) {
        utf8.resize(static_cast<size_t>(n));
        WideCharToMultiByte(CP_UTF8, 0, text.data(), static_cast<int>(text.size()), utf8.data(), n, nullptr, nullptr);
    }
    static const char *hex = "0123456789ABCDEF";
    std::wstring out;
    out.reserve(utf8.size() * 3);
    for (unsigned char c : utf8) {
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_' ||
            c == '.' || c == '~') {
            out.push_back(static_cast<wchar_t>(c));
        } else {
            out.push_back(L'%');
            out.push_back(static_cast<wchar_t>(hex[c >> 4]));
            out.push_back(static_cast<wchar_t>(hex[c & 0xF]));
        }
    }
    return out;
}

/* Chromium refuses URLs longer than 2 MiB characters. */
static const size_t kMaxDataUrl = 2 * 1024 * 1024 - 64;

static std::wstring cookiesJson(ICoreWebView2CookieList *list) {
    std::wstring json = L"[";
    UINT count = 0;
    list->get_Count(&count);
    bool first = true;
    for (UINT i = 0; i < count; i++) {
        ComPtr<ICoreWebView2Cookie> c;
        if (FAILED(list->GetValueAtIndex(i, &c)) || !c) continue;
        LPWSTR name = nullptr, value = nullptr, domain = nullptr, path = nullptr;
        c->get_Name(&name);
        c->get_Value(&value);
        c->get_Domain(&domain);
        c->get_Path(&path);
        BOOL secure = FALSE, httpOnly = FALSE, session = FALSE;
        c->get_IsSecure(&secure);
        c->get_IsHttpOnly(&httpOnly);
        c->get_IsSession(&session);
        double expires = 0;
        c->get_Expires(&expires);
        COREWEBVIEW2_COOKIE_SAME_SITE_KIND sameSite = COREWEBVIEW2_COOKIE_SAME_SITE_KIND_LAX;
        c->get_SameSite(&sameSite);
        const wchar_t *ss = sameSite == COREWEBVIEW2_COOKIE_SAME_SITE_KIND_NONE     ? L"None"
                            : sameSite == COREWEBVIEW2_COOKIE_SAME_SITE_KIND_STRICT ? L"Strict"
                                                                                     : L"Lax";
        if (!first) json += L",";
        first = false;
        json += L"{\"name\":";
        appendJsonString(json, name);
        json += L",\"value\":";
        appendJsonString(json, value);
        json += L",\"domain\":";
        appendJsonString(json, domain);
        json += L",\"path\":";
        appendJsonString(json, path ? path : L"/");
        json += L",\"secure\":";
        json += secure ? L"true" : L"false";
        json += L",\"httpOnly\":";
        json += httpOnly ? L"true" : L"false";
        json += L",\"sessionOnly\":";
        json += session ? L"true" : L"false";
        json += L",\"expiresDate\":";
        json += std::to_wstring(session ? 0LL : static_cast<long long>(expires * 1000.0));
        json += L",\"sameSite\":\"";
        json += ss;
        json += L"\"}";
        for (LPWSTR p : {name, value, domain, path}) {
            if (p) CoTaskMemFree(p);
        }
    }
    json += L"]";
    return json;
}

extern "C" {

/* ── Navigation ──────────────────────────────────────────────────────── */

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeLoadUrl(
    JNIEnv *env, jclass, jlong handle, jstring url, jobjectArray names, jobjectArray values) {
    std::wstring wurl = webview_jstring(env, url);
    std::vector<std::pair<std::wstring, std::wstring>> headers;
    if (names && values) {
        jsize count = env->GetArrayLength(names);
        jsize vcount = env->GetArrayLength(values);
        for (jsize i = 0; i < count && i < vcount; i++) {
            auto jn = static_cast<jstring>(env->GetObjectArrayElement(names, i));
            auto jv = static_cast<jstring>(env->GetObjectArrayElement(values, i));
            if (jn && jv) headers.emplace_back(webview_jstring(env, jn), webview_jstring(env, jv));
            if (jn) env->DeleteLocalRef(jn);
            if (jv) env->DeleteLocalRef(jv);
        }
    }
    webview_post(handle, [wurl, headers](WebView *v) {
        if (!headers.empty()) {
            ComPtr<ICoreWebView2_2> wv2;
            ComPtr<ICoreWebView2Environment2> env2;
            ComPtr<ICoreWebView2WebResourceRequest> request;
            ComPtr<ICoreWebView2HttpRequestHeaders> hdrs;
            ComPtr<ICoreWebView2Environment> environment;
            ComPtr<ICoreWebView2_2> core2;
            if (SUCCEEDED(v->webview.As(&wv2)) && wv2 && SUCCEEDED(wv2->get_Environment(&environment)) &&
                environment && SUCCEEDED(environment.As(&env2)) && env2 &&
                SUCCEEDED(env2->CreateWebResourceRequest(wurl.c_str(), L"GET", nullptr, L"", &request)) &&
                request && SUCCEEDED(request->get_Headers(&hdrs)) && hdrs) {
                for (auto &h : headers) hdrs->SetHeader(h.first.c_str(), h.second.c_str());
                if (SUCCEEDED(wv2->NavigateWithWebResourceRequest(request.Get()))) return;
            }
        }
        v->webview->Navigate(wurl.c_str());
    });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeLoadHtml(
    JNIEnv *env, jclass, jlong handle, jstring html, jstring baseUrl) {
    std::wstring text = webview_jstring(env, html);
    /* Kotlin hands an http(s) URL already spelled as WebView2 requests it, or null. */
    std::wstring base = baseUrl ? webview_jstring(env, baseUrl) : std::wstring();
    webview_post(handle, [text, base](WebView *v) {
        /* A data: URL keeps back/forward history; NavigateToString does not. Past Chromium's
         * 2 MiB URL limit the page is served from memory instead (NavigateToString has the
         * same 2 MB cap), under its own URL so history still works. A base URL is honoured
         * the same way: the page is served from memory at that very URL, which gives it its
         * origin and the Referer of its subresources (Android's loadDataWithBaseURL). */
        std::wstring url = L"data:text/html;charset=utf-8," + percentEncode(text);
        if (base.empty() && url.size() <= kMaxDataUrl) {
            v->webview->Navigate(url.c_str());
            return;
        }
        static std::atomic<long long> served{0};
        std::wstring pageUrl =
            !base.empty() ? base
                          : std::wstring(WEBVIEW_SERVED_ORIGIN) + L"page/" + std::to_wstring(served.fetch_add(1));
        if (!base.empty() && v->servedFilters.insert(base).second) {
            v->webview->AddWebResourceRequestedFilter(base.c_str(), COREWEBVIEW2_WEB_RESOURCE_CONTEXT_DOCUMENT);
        }
        /* Reloading the same base URL serves the new page, not the first one. */
        for (auto it = v->servedPages.begin(); it != v->servedPages.end();) {
            it = it->first == pageUrl ? v->servedPages.erase(it) : it + 1;
        }
        auto body = std::make_shared<std::string>();
        int n = WideCharToMultiByte(CP_UTF8, 0, text.data(), static_cast<int>(text.size()), nullptr, 0, nullptr, nullptr);
        if (n > 0) {
            body->resize(static_cast<size_t>(n));
            WideCharToMultiByte(CP_UTF8, 0, text.data(), static_cast<int>(text.size()), body->data(), n, nullptr, nullptr);
        }
        v->servedPages.emplace_back(pageUrl, body);
        if (v->servedPages.size() > 4) v->servedPages.erase(v->servedPages.begin());
        v->webview->Navigate(pageUrl.c_str());
    });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeGoBack(
    JNIEnv *, jclass, jlong handle) {
    webview_post(handle, [](WebView *v) { v->webview->GoBack(); });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeGoForward(
    JNIEnv *, jclass, jlong handle) {
    webview_post(handle, [](WebView *v) { v->webview->GoForward(); });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeReload(
    JNIEnv *, jclass, jlong handle) {
    webview_post(handle, [](WebView *v) { v->webview->Reload(); });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeStopLoading(
    JNIEnv *, jclass, jlong handle) {
    webview_post(handle, [](WebView *v) { v->webview->Stop(); });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeSetZoomLevel(
    JNIEnv *, jclass, jlong handle, jdouble zoom) {
    if (zoom <= 0.0) return;
    webview_post(handle, [zoom](WebView *v) { v->controller->put_ZoomFactor(zoom); });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeFocus(
    JNIEnv *, jclass, jlong handle) {
    webview_post(handle, [](WebView *v) { v->controller->MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC); });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeOpenDevTools(
    JNIEnv *, jclass, jlong handle) {
    webview_post(handle, [](WebView *v) { v->webview->OpenDevToolsWindow(); });
}

/* ── Published state (any thread) ────────────────────────────────────── */

JNIEXPORT jboolean JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeCanGoBack(
    JNIEnv *, jclass, jlong handle) {
    WebView *v = webview_lookup(handle);
    return v && v->canGoBack.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeCanGoForward(
    JNIEnv *, jclass, jlong handle) {
    WebView *v = webview_lookup(handle);
    return v && v->canGoForward.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeIsLoading(
    JNIEnv *, jclass, jlong handle) {
    WebView *v = webview_lookup(handle);
    return v && v->isLoading.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeCompletedNavigations(
    JNIEnv *, jclass, jlong handle) {
    WebView *v = webview_lookup(handle);
    return v ? v->completedNavigations.load() : -1;
}

JNIEXPORT jstring JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeCurrentUrl(
    JNIEnv *env, jclass, jlong handle) {
    WebView *v = webview_lookup(handle);
    if (!v) return nullptr;
    std::wstring copy;
    {
        std::lock_guard<std::mutex> lock(v->mutex);
        copy = v->source;
    }
    return copy.empty() ? nullptr : webview_new_string(env, copy);
}

JNIEXPORT jstring JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeGetTitle(
    JNIEnv *env, jclass, jlong handle) {
    WebView *v = webview_lookup(handle);
    if (!v) return nullptr;
    std::wstring copy;
    {
        std::lock_guard<std::mutex> lock(v->mutex);
        copy = v->title;
    }
    return copy.empty() ? nullptr : webview_new_string(env, copy);
}

/* ── Scripts ─────────────────────────────────────────────────────────── */

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeEvaluateJavaScript(
    JNIEnv *env, jclass, jlong handle, jlong requestId, jstring script) {
    std::wstring w = webview_jstring(env, script);
    webview_post(
        handle,
        [w, handle, requestId](WebView *v) {
            HRESULT hr = v->webview->ExecuteScript(
                w.c_str(), Callback<ICoreWebView2ExecuteScriptCompletedHandler>(
                               [handle, requestId](HRESULT result, LPCWSTR json) -> HRESULT {
                                   webview_on_js_result(handle, requestId, SUCCEEDED(result) ? json : nullptr);
                                   return S_OK;
                               }).Get());
            if (FAILED(hr)) webview_on_js_result(handle, requestId, nullptr);
        },
        [handle, requestId]() { webview_on_js_result(handle, requestId, nullptr); });
}

/* ── Cookies ─────────────────────────────────────────────────────────── */

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeGetCookies(
    JNIEnv *env, jclass, jlong handle, jlong requestId, jstring url) {
    std::wstring wurl = webview_jstring(env, url);
    auto fail = [handle, requestId]() { webview_on_cookies(handle, requestId, nullptr); };
    webview_post(
        handle,
        [wurl, handle, requestId, fail](WebView *v) {
            if (!v->cookieManager) return fail();
            HRESULT hr = v->cookieManager->GetCookies(
                wurl.c_str(), Callback<ICoreWebView2GetCookiesCompletedHandler>(
                                  [handle, requestId](HRESULT result, ICoreWebView2CookieList *list) -> HRESULT {
                                      if (FAILED(result) || !list) {
                                          webview_on_cookies(handle, requestId, nullptr);
                                      } else {
                                          std::wstring json = cookiesJson(list);
                                          webview_on_cookies(handle, requestId, &json);
                                      }
                                      return S_OK;
                                  }).Get());
            if (FAILED(hr)) fail();
        },
        fail);
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeSetCookie(
    JNIEnv *env, jclass, jlong handle, jlong requestId, jstring name, jstring value, jstring domain, jstring path,
    jboolean secure, jboolean httpOnly, jlong expiresMs, jstring sameSite) {
    std::wstring n = webview_jstring(env, name), val = webview_jstring(env, value);
    std::wstring d = webview_jstring(env, domain), p = webview_jstring(env, path), ss = webview_jstring(env, sameSite);
    if (p.empty()) p = L"/";
    bool sec = secure == JNI_TRUE, http = httpOnly == JNI_TRUE;
    /* Answered once the cookie is stored, so a getCookies issued after setCookie returns
     * sees it: AddOrUpdateCookie is itself synchronous on the UI thread. */
    auto done = [handle, requestId]() {
        std::wstring empty = L"[]";
        webview_on_cookies(handle, requestId, &empty);
    };
    auto fail = [handle, requestId]() { webview_on_cookies(handle, requestId, nullptr); };
    webview_post(
        handle,
        [=](WebView *v) {
            ComPtr<ICoreWebView2Cookie> cookie;
            if (!v->cookieManager || FAILED(v->cookieManager->CreateCookie(n.c_str(), val.c_str(), d.c_str(),
                                                                           p.c_str(), &cookie)) || !cookie) {
                return fail();
            }
            cookie->put_IsSecure(sec ? TRUE : FALSE);
            cookie->put_IsHttpOnly(http ? TRUE : FALSE);
            if (expiresMs > 0) cookie->put_Expires(static_cast<double>(expiresMs) / 1000.0);
            if (!ss.empty()) {
                COREWEBVIEW2_COOKIE_SAME_SITE_KIND kind = COREWEBVIEW2_COOKIE_SAME_SITE_KIND_LAX;
                if (_wcsicmp(ss.c_str(), L"None") == 0) kind = COREWEBVIEW2_COOKIE_SAME_SITE_KIND_NONE;
                else if (_wcsicmp(ss.c_str(), L"Strict") == 0) kind = COREWEBVIEW2_COOKIE_SAME_SITE_KIND_STRICT;
                cookie->put_SameSite(kind);
            }
            if (FAILED(v->cookieManager->AddOrUpdateCookie(cookie.Get()))) return fail();
            done();
        },
        fail);
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeRemoveCookies(
    JNIEnv *env, jclass, jlong handle, jlong requestId, jstring url) {
    /* null url: every cookie of the profile. */
    bool all = url == nullptr;
    std::wstring wurl = webview_jstring(env, url);
    auto done = [handle, requestId]() {
        std::wstring empty = L"[]";
        webview_on_cookies(handle, requestId, &empty);
    };
    auto fail = [handle, requestId]() { webview_on_cookies(handle, requestId, nullptr); };
    webview_post(
        handle,
        [=](WebView *v) {
            if (!v->cookieManager) return fail();
            if (all) {
                v->cookieManager->DeleteAllCookies();
                return done();
            }
            ComPtr<ICoreWebView2CookieManager> cm = v->cookieManager;
            HRESULT hr = cm->GetCookies(
                wurl.c_str(), Callback<ICoreWebView2GetCookiesCompletedHandler>(
                                  [cm, done](HRESULT result, ICoreWebView2CookieList *list) -> HRESULT {
                                      UINT count = 0;
                                      if (SUCCEEDED(result) && list) list->get_Count(&count);
                                      for (UINT i = 0; i < count; i++) {
                                          ComPtr<ICoreWebView2Cookie> c;
                                          if (SUCCEEDED(list->GetValueAtIndex(i, &c)) && c) cm->DeleteCookie(c.Get());
                                      }
                                      done();
                                      return S_OK;
                                  }).Get());
            if (FAILED(hr)) fail();
        },
        fail);
}

/* ── Capture ─────────────────────────────────────────────────────────── */

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeCaptureScreenshot(
    JNIEnv *, jclass, jlong handle, jlong requestId) {
    auto fail = [handle, requestId]() { webview_on_screenshot(handle, requestId, nullptr); };
    webview_post(
        handle,
        [handle, requestId, fail](WebView *v) {
            ComPtr<IStream> stream;
            stream.Attach(SHCreateMemStream(nullptr, 0));
            if (!stream) return fail();
            HRESULT hr = v->webview->CapturePreview(
                COREWEBVIEW2_CAPTURE_PREVIEW_IMAGE_FORMAT_PNG, stream.Get(),
                Callback<ICoreWebView2CapturePreviewCompletedHandler>([handle, requestId, stream](HRESULT result) -> HRESULT {
                    std::vector<BYTE> png;
                    STATSTG stat{};
                    if (SUCCEEDED(result) && SUCCEEDED(stream->Stat(&stat, STATFLAG_NONAME)) &&
                        stat.cbSize.QuadPart > 0) {
                        png.resize(static_cast<size_t>(stat.cbSize.QuadPart));
                        LARGE_INTEGER zero{};
                        ULONG read = 0;
                        stream->Seek(zero, STREAM_SEEK_SET, nullptr);
                        stream->Read(png.data(), static_cast<ULONG>(png.size()), &read);
                        png.resize(read);
                    }
                    webview_on_screenshot(handle, requestId, png.empty() ? nullptr : &png);
                    return S_OK;
                }).Get());
            if (FAILED(hr)) fail();
        },
        fail);
}

}  /* extern "C" */
