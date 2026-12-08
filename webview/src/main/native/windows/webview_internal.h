/*
 * Windows WebView2 backend of the webview module (CompositionController + DirectComposition).
 * Not a public API: shared by the webview_*.cpp units only. Design and the bugs each rule
 * fixes: docs/internals/webview.md.
 *
 * Threading: everything WebView2 / DComp / the subclass touches runs on the thread that owns
 * the parent HWND (Tao's event-loop thread). JNI entry points called from any other thread
 * post their work there (webview_post). Getters read state the UI thread publishes under
 * WebView::mutex or in atomics.
 */
#ifndef NUCLEUS_WEBVIEW_INTERNAL_H
#define NUCLEUS_WEBVIEW_INTERNAL_H

#include <jni.h>
#include <windows.h>
#include <windowsx.h>
#include <unknwn.h>
#include <wrl.h>
#include <dcomp.h>
#include <WebView2.h>

#include <atomic>
#include <functional>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <vector>

using Microsoft::WRL::ComPtr;

struct Host;
struct EnvEntry;

struct CreateOptions {
    std::wstring userAgent;
    std::wstring dataDirectory;
    std::wstring initScript;
    std::wstring jsBridgeScript;
    bool incognito = false;
    bool enableDevtools = false;
    bool javascriptEnabled = true;
    double zoomLevel = 1.0;
    bool transparent = false;
    COREWEBVIEW2_COLOR background{255, 255, 255, 255};
};

/** One WebView. Owned by the handle table; touched on the UI thread only, except where noted. */
struct WebView {
    jlong handle = 0;
    HWND parent = nullptr;
    DWORD uiThread = 0;
    Host *host = nullptr;
    EnvEntry *env = nullptr;
    CreateOptions options;

    ComPtr<ICoreWebView2CompositionController> compController;
    ComPtr<ICoreWebView2Controller> controller;
    ComPtr<ICoreWebView2> webview;
    ComPtr<ICoreWebView2CookieManager> cookieManager;
    ComPtr<IDCompositionVisual> visual;

    /* Work queued before the controller exists, run in order once it does; the second
     * function answers the caller when the view fails or goes first. */
    std::vector<std::pair<std::function<void(WebView *)>, std::function<void()>>> pending;
    bool ready = false;
    /* Read from any thread by webview_post: work for a dead view is dropped, not posted. */
    std::atomic<bool> failed{false};
    std::atomic<bool> closed{false};

    int xPx = 0;
    int yPx = 0;
    int widthPx = 1;
    int heightPx = 1;
    float cornerRadiusPx = 0.0f;
    HCURSOR cursor = nullptr;

    /* Published to any thread. */
    std::atomic<bool> isLoading{false};
    std::atomic<bool> canGoBack{false};
    std::atomic<bool> canGoForward{false};
    /* Main-frame navigations that ended (NavigationCompleted), succeeded or not. */
    std::atomic<jlong> completedNavigations{0};
    std::mutex mutex;
    std::wstring source;
    std::wstring title;

    EventRegistrationToken navigationStarting{};
    EventRegistrationToken navigationCompleted{};
    EventRegistrationToken sourceChanged{};
    EventRegistrationToken historyChanged{};
    EventRegistrationToken titleChanged{};
    EventRegistrationToken cursorChanged{};
    EventRegistrationToken webMessage{};
    EventRegistrationToken resourceRequested{};

    /* Pages too large for a data: URL, served from memory by URL (UI thread only). The
     * last few stay so back/forward can reload them. */
    std::vector<std::pair<std::wstring, std::shared_ptr<std::string>>> servedPages;
    /* Base URLs of loadHtml pages with a WebResourceRequested filter of their own (UI thread). */
    std::set<std::wstring> servedFilters;
};

/* Origin of the pages served from memory (loadHtml past the data: URL limit). */
#define WEBVIEW_SERVED_ORIGIN L"https://nucleus-webview.invalid/"


/** Per parent HWND: one DComp target (a window takes only one), the subclass, the views. */
struct Host {
    HWND hwnd = nullptr;
    ComPtr<IDCompositionDevice> device;
    ComPtr<IDCompositionTarget> target;
    ComPtr<IDCompositionVisual> container;
    /* Bottom to top: the last one added is drawn and hit-tested first. */
    std::vector<WebView *> views;
    /* The view a replayed press went to: it keeps the gesture until the release, even
     * once the pointer leaves its rect (a text selection dragged out of it). */
    WebView *pressed = nullptr;
    /* The view the last replayed move went to, told when the pointer leaves it. */
    WebView *hovered = nullptr;
};

/* NUCLEUS_WEBVIEW_TRACE=1: one line per step on stderr, to locate a hang or a lost call. */
void webview_trace(const char *fmt, ...);
#define WV_TRACE(...) webview_trace(__VA_ARGS__)

/* ── webview_jni.cpp ─────────────────────────────────────────────────── */
JNIEnv *webview_env(void);
void webview_on_js_result(jlong handle, jlong requestId, const wchar_t *json);
void webview_on_ipc(jlong handle, const wchar_t *message);
bool webview_on_navigate(jlong handle, const std::wstring &url);
void webview_on_cookies(jlong handle, jlong requestId, const std::wstring *json);
void webview_on_screenshot(jlong handle, jlong requestId, const std::vector<BYTE> *png);
void webview_on_create_failed(jlong handle, HRESULT hr);
void webview_on_load_error(jlong handle, jlong navigation, int code, const wchar_t *description);
std::wstring webview_jstring(JNIEnv *env, jstring s);
jstring webview_new_string(JNIEnv *env, const std::wstring &s);

/* ── webview_host.cpp ────────────────────────────────────────────────── */
Host *host_attach(WebView *view);
void host_detach(WebView *view);
void host_commit(Host *host);
void host_apply_bounds(WebView *view);
UINT webview_invoke_message(void);

/* ── webview_view.cpp ────────────────────────────────────────────────── */
WebView *webview_lookup(jlong handle);
/**
 * Runs [op] on the view's UI thread once it is ready: now when called there and ready,
 * queued when not ready yet, posted when called from another thread. [dropped] runs instead
 * (on whichever thread finds out) when the view is gone or failed.
 */
void webview_post(jlong handle, std::function<void(WebView *)> op, std::function<void()> dropped = nullptr);
void webview_run_invoke(LPARAM payload);
void webview_close_all(Host *host);

#endif /* NUCLEUS_WEBVIEW_INTERNAL_H */
