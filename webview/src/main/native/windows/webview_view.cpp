/*
 * View lifecycle: the handle table, the marshalling to the UI thread, asynchronous creation
 * and release.
 *
 * Creation used to pump a nested GetMessage loop until WebView2 answered. Every Tao event
 * (frames, input, a window closing) then ran inside the composition that created the view,
 * and a WM_QUIT taken by that loop was lost, so the app could not exit. Creation is now
 * asynchronous on the window's own loop; work requested meanwhile is queued and run in order.
 */
#include "webview_internal.h"

#include <shlobj.h>
#include <shlwapi.h>

#include <filesystem>
#include <map>
#include <unordered_map>

using Microsoft::WRL::Callback;

/* ── WebView2Loader.dll ──────────────────────────────────────────────── */

typedef HRESULT(STDMETHODCALLTYPE *PFN_CreateEnv)(
    PCWSTR, PCWSTR, ICoreWebView2EnvironmentOptions *,
    ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler *);

static PFN_CreateEnv loaderEntry() {
    static PFN_CreateEnv entry = []() -> PFN_CreateEnv {
        HMODULE self = nullptr;
        GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                           reinterpret_cast<LPCWSTR>(&loaderEntry), &self);
        wchar_t path[MAX_PATH];
        HMODULE loader = nullptr;
        if (self && GetModuleFileNameW(self, path, MAX_PATH) > 0) {
            /* Next to this library, never through the process-wide SetDllDirectory the
             * old code changed for the whole JVM. */
            std::wstring p(path);
            p = p.substr(0, p.find_last_of(L"\\/") + 1) + L"WebView2Loader.dll";
            loader = LoadLibraryExW(p.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
        }
        if (!loader) loader = LoadLibraryW(L"WebView2Loader.dll");
        if (!loader) return nullptr;
        return reinterpret_cast<PFN_CreateEnv>(GetProcAddress(loader, "CreateCoreWebView2EnvironmentWithOptions"));
    }();
    return entry;
}

/* ── Handle table ────────────────────────────────────────────────────── */

static std::mutex g_tableMutex;
static std::unordered_map<jlong, WebView *> g_views;
static std::atomic<jlong> g_nextHandle{1};

WebView *webview_lookup(jlong handle) {
    std::lock_guard<std::mutex> lock(g_tableMutex);
    auto it = g_views.find(handle);
    return it == g_views.end() ? nullptr : it->second;
}

/* ── Environments (UI thread only) ──────────────────────────────────── */

/* One environment per user data folder: views sharing a folder share a browser process. */
struct EnvEntry {
    std::wstring folder;
    bool removeFolder = false;  // incognito: the folder is ours to delete
    ComPtr<ICoreWebView2Environment> env;
    HRESULT result = S_OK;
    bool creating = false;
    int users = 0;
    std::vector<jlong> waiting;
};

static std::map<std::wstring, EnvEntry *> g_envs;

static void startController(WebView *v);
static void failView(WebView *v, HRESULT hr);

static void releaseEnv(EnvEntry *e) {
    if (!e || --e->users > 0) return;
    g_envs.erase(e->folder);
    if (e->removeFolder && e->env) {
        /* The browser process holds the folder until it exits, which it does once its last
         * view is closed. The handler keeps the environment alive until then (the event is
         * never raised for an environment already released) and drops it, and itself, there. */
        ComPtr<ICoreWebView2Environment5> env5;
        if (SUCCEEDED(e->env.As(&env5)) && env5) {
            std::wstring folder = e->folder;
            auto token = std::make_shared<EventRegistrationToken>();
            auto keep = std::make_shared<ComPtr<ICoreWebView2Environment5>>(env5);
            env5->add_BrowserProcessExited(
                Callback<ICoreWebView2BrowserProcessExitedEventHandler>(
                    [folder, token, keep](ICoreWebView2Environment *, ICoreWebView2BrowserProcessExitedEventArgs *) -> HRESULT {
                        std::error_code ec;
                        std::filesystem::remove_all(folder, ec);
                        ComPtr<ICoreWebView2Environment5> env = *keep;
                        keep->Reset();
                        if (env) env->remove_BrowserProcessExited(*token);
                        return S_OK;
                    }).Get(),
                token.get());
        }
    }
    delete e;
}

static std::wstring defaultFolder(const CreateOptions &o) {
    if (!o.dataDirectory.empty()) return o.dataDirectory;
    wchar_t tmp[MAX_PATH];
    GetTempPathW(MAX_PATH, tmp);
    static std::atomic<int> counter{0};
    return std::wstring(tmp) + L"nucleus-webview-incognito-" + std::to_wstring(GetCurrentProcessId()) + L"-" +
           std::to_wstring(counter.fetch_add(1));
}

static void acquireEnv(WebView *v) {
    std::wstring folder = defaultFolder(v->options);
    bool incognito = v->options.dataDirectory.empty();
    EnvEntry *e = nullptr;
    auto it = g_envs.find(folder);
    if (it != g_envs.end()) {
        e = it->second;
    } else {
        e = new EnvEntry();
        e->folder = folder;
        e->removeFolder = incognito;
        g_envs[folder] = e;
    }
    e->users++;
    v->env = e;
    if (e->env) {
        startController(v);
        return;
    }
    e->waiting.push_back(v->handle);
    if (e->creating) return;
    e->creating = true;
    PFN_CreateEnv create = loaderEntry();
    HRESULT hr = create ? create(nullptr, folder.c_str(), nullptr,
        Callback<ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler>(
            [folder](HRESULT result, ICoreWebView2Environment *env) -> HRESULT {
                auto found = g_envs.find(folder);
                if (found == g_envs.end()) return S_OK;
                EnvEntry *entry = found->second;
                entry->creating = false;
                entry->result = result;
                if (SUCCEEDED(result) && env) entry->env = env;
                std::vector<jlong> waiting;
                waiting.swap(entry->waiting);
                for (jlong h : waiting) {
                    WebView *w = webview_lookup(h);
                    if (!w || w->closed) continue;
                    if (entry->env) startController(w); else failView(w, FAILED(result) ? result : E_FAIL);
                }
                return S_OK;
            }).Get())
        : HRESULT_FROM_WIN32(ERROR_MOD_NOT_FOUND);
    if (FAILED(hr)) {
        e->creating = false;
        std::vector<jlong> waiting;
        waiting.swap(e->waiting);
        for (jlong h : waiting) {
            if (WebView *w = webview_lookup(h)) failView(w, hr);
        }
    }
}

/* ── Events ──────────────────────────────────────────────────────────── */

static void publishSource(WebView *v) {
    LPWSTR src = nullptr;
    if (SUCCEEDED(v->webview->get_Source(&src)) && src) {
        std::lock_guard<std::mutex> lock(v->mutex);
        v->source.assign(src);
    }
    if (src) CoTaskMemFree(src);
}

static void publishTitle(WebView *v) {
    LPWSTR title = nullptr;
    if (SUCCEEDED(v->webview->get_DocumentTitle(&title)) && title) {
        std::lock_guard<std::mutex> lock(v->mutex);
        v->title.assign(title);
    }
    if (title) CoTaskMemFree(title);
}

static void publishHistory(WebView *v) {
    BOOL b = FALSE;
    if (SUCCEEDED(v->webview->get_CanGoBack(&b))) v->canGoBack.store(b == TRUE);
    if (SUCCEEDED(v->webview->get_CanGoForward(&b))) v->canGoForward.store(b == TRUE);
}

/* WebView2 gives a status, no message: the text of each COREWEBVIEW2_WEB_ERROR_STATUS. */
static const wchar_t *webErrorDescription(COREWEBVIEW2_WEB_ERROR_STATUS status) {
    switch (status) {
    case COREWEBVIEW2_WEB_ERROR_STATUS_CERTIFICATE_COMMON_NAME_IS_INCORRECT:
        return L"The certificate's common name does not match the host name";
    case COREWEBVIEW2_WEB_ERROR_STATUS_CERTIFICATE_EXPIRED: return L"The certificate has expired";
    case COREWEBVIEW2_WEB_ERROR_STATUS_CLIENT_CERTIFICATE_CONTAINS_ERRORS:
        return L"The client certificate contains errors";
    case COREWEBVIEW2_WEB_ERROR_STATUS_CERTIFICATE_REVOKED: return L"The certificate has been revoked";
    case COREWEBVIEW2_WEB_ERROR_STATUS_CERTIFICATE_IS_INVALID: return L"The certificate is invalid";
    case COREWEBVIEW2_WEB_ERROR_STATUS_SERVER_UNREACHABLE: return L"The server is unreachable";
    case COREWEBVIEW2_WEB_ERROR_STATUS_TIMEOUT: return L"The connection timed out";
    case COREWEBVIEW2_WEB_ERROR_STATUS_ERROR_HTTP_INVALID_SERVER_RESPONSE:
        return L"The server returned an invalid or unrecognized response";
    case COREWEBVIEW2_WEB_ERROR_STATUS_CONNECTION_ABORTED: return L"The connection was aborted";
    case COREWEBVIEW2_WEB_ERROR_STATUS_CONNECTION_RESET: return L"The connection was reset";
    case COREWEBVIEW2_WEB_ERROR_STATUS_DISCONNECTED: return L"The Internet connection has been lost";
    case COREWEBVIEW2_WEB_ERROR_STATUS_CANNOT_CONNECT: return L"Cannot connect to the destination";
    case COREWEBVIEW2_WEB_ERROR_STATUS_HOST_NAME_NOT_RESOLVED: return L"The host name could not be resolved";
    case COREWEBVIEW2_WEB_ERROR_STATUS_OPERATION_CANCELED: return L"The operation was canceled";
    case COREWEBVIEW2_WEB_ERROR_STATUS_REDIRECT_FAILED: return L"The request redirect failed";
    case COREWEBVIEW2_WEB_ERROR_STATUS_UNEXPECTED_ERROR: return L"An unexpected error occurred";
    case COREWEBVIEW2_WEB_ERROR_STATUS_VALID_AUTHENTICATION_CREDENTIALS_REQUIRED:
        return L"Valid authentication credentials are required";
    case COREWEBVIEW2_WEB_ERROR_STATUS_VALID_PROXY_AUTHENTICATION_REQUIRED:
        return L"Valid proxy authentication credentials are required";
    default: return L"The navigation failed";
    }
}

/*
 * A main-frame load that failed, for errorsForCurrentRequest (#999), tagged with the count of the
 * navigation it ends (counted first, as on macOS and Linux). A load cancelled by the one replacing
 * it or refused by a navigation listener (OPERATION_CANCELED) is no error, nor is an HTTP error
 * status: the server answered with a page, which WebKit and Android do not report either.
 */
static void reportCompletion(WebView *w, ICoreWebView2NavigationCompletedEventArgs *args) {
    jlong navigation = w->completedNavigations.fetch_add(1) + 1;
    BOOL success = TRUE;
    if (!args || FAILED(args->get_IsSuccess(&success)) || success) return;
    COREWEBVIEW2_WEB_ERROR_STATUS status = COREWEBVIEW2_WEB_ERROR_STATUS_UNKNOWN;
    args->get_WebErrorStatus(&status);
    if (status == COREWEBVIEW2_WEB_ERROR_STATUS_OPERATION_CANCELED) return;
    ComPtr<ICoreWebView2NavigationCompletedEventArgs2> args2;
    int httpStatus = 0;
    if (SUCCEEDED(args->QueryInterface(IID_PPV_ARGS(&args2))) && args2) args2->get_HttpStatusCode(&httpStatus);
    if (httpStatus != 0) return;
    webview_on_load_error(w->handle, navigation, static_cast<int>(status), webErrorDescription(status));
}

static void hookEvents(WebView *v) {
    jlong h = v->handle;
    v->webview->add_NavigationStarting(
        Callback<ICoreWebView2NavigationStartingEventHandler>(
            [h](ICoreWebView2 *, ICoreWebView2NavigationStartingEventArgs *args) -> HRESULT {
                WebView *w = webview_lookup(h);
                if (!w) return S_OK;
                LPWSTR uri = nullptr;
                std::wstring url;
                if (SUCCEEDED(args->get_Uri(&uri)) && uri) url.assign(uri);
                if (uri) CoTaskMemFree(uri);
                /* Internal documents are never offered to the listeners. */
                bool internal = url.rfind(L"about:", 0) == 0 || url.rfind(L"data:", 0) == 0 ||
                                url.rfind(L"blob:", 0) == 0 || url.rfind(WEBVIEW_SERVED_ORIGIN, 0) == 0;
                /* A loadHtml page served at its base URL is internal too. */
                for (auto &page : w->servedPages) {
                    if (page.first == url) internal = true;
                }
                if (!url.empty() && !internal && !webview_on_navigate(h, url)) {
                    args->put_Cancel(TRUE);
                    return S_OK;
                }
                /* The listener may have released this view. */
                if (!(w = webview_lookup(h))) return S_OK;
                /* Loading first, then the new URL: a poll in between saw "not loading, has a
                 * URL" and called a page that did not exist yet Finished. */
                w->isLoading.store(true);
                {
                    std::lock_guard<std::mutex> lock(w->mutex);
                    w->source = url;
                }
                return S_OK;
            }).Get(),
        &v->navigationStarting);
    v->webview->add_NavigationCompleted(
        Callback<ICoreWebView2NavigationCompletedEventHandler>(
            [h](ICoreWebView2 *, ICoreWebView2NavigationCompletedEventArgs *args) -> HRESULT {
                WebView *w = webview_lookup(h);
                if (!w) return S_OK;
                reportCompletion(w, args);
                publishSource(w);
                publishTitle(w);
                publishHistory(w);
                w->isLoading.store(false);
                return S_OK;
            }).Get(),
        &v->navigationCompleted);
    v->webview->add_SourceChanged(
        Callback<ICoreWebView2SourceChangedEventHandler>(
            [h](ICoreWebView2 *, ICoreWebView2SourceChangedEventArgs *) -> HRESULT {
                if (WebView *w = webview_lookup(h)) publishSource(w);
                return S_OK;
            }).Get(),
        &v->sourceChanged);
    v->webview->add_HistoryChanged(
        Callback<ICoreWebView2HistoryChangedEventHandler>(
            [h](ICoreWebView2 *, IUnknown *) -> HRESULT {
                if (WebView *w = webview_lookup(h)) publishHistory(w);
                return S_OK;
            }).Get(),
        &v->historyChanged);
    v->webview->add_DocumentTitleChanged(
        Callback<ICoreWebView2DocumentTitleChangedEventHandler>(
            [h](ICoreWebView2 *, IUnknown *) -> HRESULT {
                if (WebView *w = webview_lookup(h)) publishTitle(w);
                return S_OK;
            }).Get(),
        &v->titleChanged);
    v->compController->add_CursorChanged(
        Callback<ICoreWebView2CursorChangedEventHandler>(
            [h](ICoreWebView2CompositionController *cc, IUnknown *) -> HRESULT {
                WebView *w = webview_lookup(h);
                if (!w) return S_OK;
                HCURSOR cursor = nullptr;
                if (FAILED(cc->get_Cursor(&cursor))) return S_OK;
                w->cursor = cursor;
                POINT pt;
                if (GetCursorPos(&pt) && ScreenToClient(w->parent, &pt) && pt.x >= w->xPx &&
                    pt.x < w->xPx + w->widthPx && pt.y >= w->yPx && pt.y < w->yPx + w->heightPx) {
                    SetCursor(cursor);
                }
                return S_OK;
            }).Get(),
        &v->cursorChanged);
    v->webview->add_WebMessageReceived(
        Callback<ICoreWebView2WebMessageReceivedEventHandler>(
            [h](ICoreWebView2 *, ICoreWebView2WebMessageReceivedEventArgs *args) -> HRESULT {
                /* Always the JSON form: TryGetWebMessageAsString hands back a NUL-terminated
                 * LPWSTR, so a message cut at its first U+0000. Kotlin decodes the literal. */
                LPWSTR json = nullptr;
                if (SUCCEEDED(args->get_WebMessageAsJson(&json)) && json) webview_on_ipc(h, json);
                if (json) CoTaskMemFree(json);
                return S_OK;
            }).Get(),
        &v->webMessage);
    v->webview->AddWebResourceRequestedFilter(WEBVIEW_SERVED_ORIGIN L"*", COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL);
    v->webview->add_WebResourceRequested(
        Callback<ICoreWebView2WebResourceRequestedEventHandler>(
            [h](ICoreWebView2 *, ICoreWebView2WebResourceRequestedEventArgs *args) -> HRESULT {
                WebView *w = webview_lookup(h);
                if (!w || !w->env || !w->env->env) return S_OK;
                ComPtr<ICoreWebView2WebResourceRequest> request;
                LPWSTR uri = nullptr;
                if (FAILED(args->get_Request(&request)) || !request || FAILED(request->get_Uri(&uri)) || !uri) {
                    return S_OK;
                }
                std::wstring url(uri);
                CoTaskMemFree(uri);
                std::shared_ptr<std::string> body;
                for (auto &page : w->servedPages) {
                    if (page.first == url) body = page.second;
                }
                /* A base URL whose page is gone (evicted) is a real address again: the network
                 * answers it. Only our own made-up origin gets a 404. */
                if (!body && url.rfind(WEBVIEW_SERVED_ORIGIN, 0) != 0) return S_OK;
                ComPtr<IStream> stream;
                if (body) {
                    stream.Attach(SHCreateMemStream(reinterpret_cast<const BYTE *>(body->data()),
                                                    static_cast<UINT>(body->size())));
                }
                ComPtr<ICoreWebView2WebResourceResponse> response;
                w->env->env->CreateWebResourceResponse(
                    stream.Get(), body ? 200 : 404, body ? L"OK" : L"Not Found",
                    L"Content-Type: text/html; charset=utf-8", &response);
                if (response) args->put_Response(response.Get());
                return S_OK;
            }).Get(),
        &v->resourceRequested);
}

static void unhookEvents(WebView *v) {
    if (v->webview) {
        v->webview->remove_NavigationStarting(v->navigationStarting);
        v->webview->remove_NavigationCompleted(v->navigationCompleted);
        v->webview->remove_SourceChanged(v->sourceChanged);
        v->webview->remove_HistoryChanged(v->historyChanged);
        v->webview->remove_DocumentTitleChanged(v->titleChanged);
        v->webview->remove_WebMessageReceived(v->webMessage);
        v->webview->remove_WebResourceRequested(v->resourceRequested);
    }
    if (v->compController) v->compController->remove_CursorChanged(v->cursorChanged);
}

/* ── Create ──────────────────────────────────────────────────────────── */

static const wchar_t *kIpcShim =
    L"(function(){if(typeof window.ipc==='undefined'){window.ipc={postMessage:function(m){"
    L"try{if(window.chrome&&window.chrome.webview){window.chrome.webview.postMessage("
    L"(typeof m==='string')?m:JSON.stringify(m));}}catch(e){}}};}})();";

static const wchar_t *kOpaqueBackground =
    L"(function(){var s=document.createElement('style');"
    L"s.textContent='html, body { background-color: #ffffff !important; }';"
    L"document.documentElement.appendChild(s);})();";

static void failView(WebView *v, HRESULT hr) {
    if (v->failed || v->closed) return;
    v->failed = true;
    auto pending = std::move(v->pending);
    v->pending.clear();
    webview_on_create_failed(v->handle, hr);
    for (auto &p : pending) {
        if (p.second) p.second();
    }
}

static void finishCreate(WebView *v, ICoreWebView2CompositionController *cc) {
    v->compController = cc;
    if (FAILED(v->compController.As(&v->controller)) || !v->controller ||
        FAILED(v->controller->get_CoreWebView2(&v->webview)) || !v->webview) {
        if (v->controller) v->controller->Close();
        failView(v, E_NOINTERFACE);
        return;
    }
    ComPtr<ICoreWebView2_2> wv2;
    if (SUCCEEDED(v->webview.As(&wv2)) && wv2) wv2->get_CookieManager(&v->cookieManager);

    const CreateOptions &o = v->options;
    ComPtr<ICoreWebView2Settings> settings;
    if (SUCCEEDED(v->webview->get_Settings(&settings)) && settings) {
        settings->put_IsScriptEnabled(o.javascriptEnabled ? TRUE : FALSE);
        settings->put_AreDevToolsEnabled(o.enableDevtools ? TRUE : FALSE);
        settings->put_IsWebMessageEnabled(TRUE);
        settings->put_IsStatusBarEnabled(FALSE);
        ComPtr<ICoreWebView2Settings2> settings2;
        if (!o.userAgent.empty() && SUCCEEDED(settings.As(&settings2)) && settings2) {
            settings2->put_UserAgent(o.userAgent.c_str());
        }
    }
    ComPtr<ICoreWebView2Controller2> controller2;
    if (SUCCEEDED(v->controller.As(&controller2)) && controller2) {
        controller2->put_DefaultBackgroundColor(o.background);
    }
    if (o.zoomLevel > 0.0) v->controller->put_ZoomFactor(o.zoomLevel);

    if (FAILED(v->host->device->CreateVisual(&v->visual)) ||
        FAILED(v->host->container->AddVisual(v->visual.Get(), TRUE, nullptr)) ||
        FAILED(v->compController->put_RootVisualTarget(v->visual.Get()))) {
        v->controller->Close();
        failView(v, E_FAIL);
        return;
    }

    v->webview->AddScriptToExecuteOnDocumentCreated(kIpcShim, nullptr);
    if (!o.jsBridgeScript.empty()) v->webview->AddScriptToExecuteOnDocumentCreated(o.jsBridgeScript.c_str(), nullptr);
    if (!o.transparent) v->webview->AddScriptToExecuteOnDocumentCreated(kOpaqueBackground, nullptr);
    if (!o.initScript.empty()) v->webview->AddScriptToExecuteOnDocumentCreated(o.initScript.c_str(), nullptr);

    hookEvents(v);
    v->controller->put_IsVisible(TRUE);
    v->ready = true;
    host_apply_bounds(v);

    auto pending = std::move(v->pending);
    v->pending.clear();
    jlong h = v->handle;
    for (auto &p : pending) {
        /* An op may release the view (a navigation listener, a callback). */
        if (webview_lookup(h) != v || v->closed) {
            if (p.second) p.second();
        } else {
            p.first(v);
        }
    }
}

static void startController(WebView *v) {
    ComPtr<ICoreWebView2Environment3> env3;
    if (FAILED(v->env->env.As(&env3)) || !env3) {
        failView(v, E_NOINTERFACE);
        return;
    }
    jlong h = v->handle;
    HRESULT hr = env3->CreateCoreWebView2CompositionController(
        v->parent,
        Callback<ICoreWebView2CreateCoreWebView2CompositionControllerCompletedHandler>(
            [h](HRESULT result, ICoreWebView2CompositionController *cc) -> HRESULT {
                WebView *w = webview_lookup(h);
                if (!w || w->closed) {
                    /* Released while WebView2 was creating it. */
                    ComPtr<ICoreWebView2Controller> orphan;
                    if (cc && SUCCEEDED(cc->QueryInterface(IID_PPV_ARGS(&orphan))) && orphan) orphan->Close();
                    return S_OK;
                }
                if (FAILED(result) || !cc) {
                    failView(w, FAILED(result) ? result : E_FAIL);
                    return S_OK;
                }
                finishCreate(w, cc);
                return S_OK;
            }).Get());
    if (FAILED(hr)) failView(v, hr);
}

/* ── Release ─────────────────────────────────────────────────────────── */

static void destroyView(WebView *v) {
    WV_TRACE("destroy view %lld (ready=%d)", v->handle, v->ready ? 1 : 0);
    {
        std::lock_guard<std::mutex> lock(g_tableMutex);
        g_views.erase(v->handle);
    }
    v->closed = true;
    auto pending = std::move(v->pending);
    v->pending.clear();
    for (auto &p : pending) {
        if (p.second) p.second();
    }
    unhookEvents(v);
    if (v->controller) v->controller->Close();
    WV_TRACE("  controller closed");
    host_detach(v);
    releaseEnv(v->env);
    v->env = nullptr;
    delete v;
}

void webview_close_all(Host *host) {
    std::vector<WebView *> views = host->views;
    for (WebView *v : views) destroyView(v);
}

/* ── Marshalling ─────────────────────────────────────────────────────── */

/* A unit of work for the UI thread: [op] waits for the view to be ready, [raw] does not. */
struct Invoke {
    jlong handle;
    std::function<void(WebView *)> op;
    std::function<void()> dropped;
    std::function<void()> raw;
};

static void runOrQueue(WebView *v, Invoke &inv) {
    if (v->failed || v->closed) {
        if (inv.dropped) inv.dropped();
    } else if (!v->ready) {
        /* A failure later drops the queue: the Kotlin side completes every request of a
         * view whose creation failed (nativeOnCreateFailed). */
        v->pending.emplace_back(std::move(inv.op), std::move(inv.dropped));
    } else {
        inv.op(v);
    }
}

void webview_run_invoke(LPARAM payload) {
    std::unique_ptr<Invoke> inv(reinterpret_cast<Invoke *>(payload));
    if (inv->raw) {
        inv->raw();
        return;
    }
    WebView *v = webview_lookup(inv->handle);
    if (!v) {
        if (inv->dropped) inv->dropped();
        return;
    }
    runOrQueue(v, *inv);
}

void webview_post(jlong handle, std::function<void(WebView *)> op, std::function<void()> dropped) {
    WebView *v = webview_lookup(handle);
    if (!v || v->failed || v->closed) {
        if (dropped) dropped();
        return;
    }
    Invoke inv{handle, std::move(op), std::move(dropped), nullptr};
    if (GetCurrentThreadId() == v->uiThread) {
        runOrQueue(v, inv);
        return;
    }
    auto *boxed = new Invoke(std::move(inv));
    if (!PostMessageW(v->parent, webview_invoke_message(), 0, reinterpret_cast<LPARAM>(boxed))) {
        if (boxed->dropped) boxed->dropped();
        delete boxed;
    }
}

/* ── JNI: create / release / bounds ──────────────────────────────────── */

extern "C" {

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeCreate(
    JNIEnv *env, jclass, jlong parentHwnd, jstring userAgent, jstring dataDirectory, jstring initScript,
    jstring jsBridgeScript, jboolean incognito, jboolean enableDevtools, jboolean javascriptEnabled,
    jdouble zoomLevel, jboolean transparent, jint backgroundArgb) {
    HWND parent = reinterpret_cast<HWND>(static_cast<uintptr_t>(parentHwnd));
    if (!parent || !IsWindow(parent)) return 0;
    if (GetWindowThreadProcessId(parent, nullptr) != GetCurrentThreadId()) return 0;
    if (!loaderEntry()) return 0;

    auto *v = new WebView();
    v->parent = parent;
    v->uiThread = GetWindowThreadProcessId(parent, nullptr);
    CreateOptions &o = v->options;
    o.userAgent = webview_jstring(env, userAgent);
    o.dataDirectory = webview_jstring(env, dataDirectory);
    o.initScript = webview_jstring(env, initScript);
    o.jsBridgeScript = webview_jstring(env, jsBridgeScript);
    if (incognito == JNI_TRUE) o.dataDirectory.clear();
    o.incognito = incognito == JNI_TRUE;
    o.enableDevtools = enableDevtools == JNI_TRUE;
    o.javascriptEnabled = javascriptEnabled == JNI_TRUE;
    o.zoomLevel = zoomLevel;
    o.transparent = transparent == JNI_TRUE;
    uint32_t argb = static_cast<uint32_t>(backgroundArgb);
    o.background = {static_cast<BYTE>(argb >> 24), static_cast<BYTE>(argb >> 16), static_cast<BYTE>(argb >> 8),
                    static_cast<BYTE>(argb)};
    if (!o.transparent) o.background.A = 255;

    v->handle = g_nextHandle.fetch_add(1);
    {
        std::lock_guard<std::mutex> lock(g_tableMutex);
        g_views[v->handle] = v;
    }
    /* The subclass and every COM object belong to the window's thread: creation runs there
     * (the composable creates views from composition, which is on it). */
    HRESULT co = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    (void)co;  // Tao's thread is already an STA; RPC_E_CHANGED_MODE is fine.
    if (!host_attach(v)) {
        destroyView(v);
        return 0;
    }
    acquireEnv(v);
    /* acquireEnv fails synchronously when the loader refuses: no handle to report to. */
    if (v->failed) {
        destroyView(v);
        return 0;
    }
    return v->handle;
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeRelease(
    JNIEnv *, jclass, jlong handle) {
    WebView *v = webview_lookup(handle);
    if (!v) return;
    if (GetCurrentThreadId() == v->uiThread) {
        destroyView(v);
        return;
    }
    /* Release ignores readiness: a raw invoke destroys whatever state it finds. */
    auto *boxed = new Invoke{handle, nullptr, nullptr, [handle]() {
                                 if (WebView *w = webview_lookup(handle)) destroyView(w);
                             }};
    if (!PostMessageW(v->parent, webview_invoke_message(), 0, reinterpret_cast<LPARAM>(boxed))) {
        delete boxed;
    }
}

/* Placement is recorded at once, ready or not (hit-testing needs it while the view comes
 * up), and applied to WebView2 when it is there. */
static void place(jlong handle, std::function<void(WebView *)> update) {
    WebView *v = webview_lookup(handle);
    if (!v || v->closed) return;
    auto apply = [handle, update]() {
        WebView *w = webview_lookup(handle);
        if (!w || w->closed) return;
        update(w);
        host_apply_bounds(w);
    };
    if (GetCurrentThreadId() == v->uiThread) {
        apply();
        return;
    }
    auto *boxed = new Invoke{handle, nullptr, nullptr, apply};
    if (!PostMessageW(v->parent, webview_invoke_message(), 0, reinterpret_cast<LPARAM>(boxed))) delete boxed;
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeSetBounds(
    JNIEnv *, jclass, jlong handle, jint x, jint y, jint w, jint h) {
    place(handle, [x, y, w, h](WebView *v) {
        v->xPx = x;
        v->yPx = y;
        v->widthPx = w < 1 ? 1 : w;
        v->heightPx = h < 1 ? 1 : h;
    });
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_webview_web_windows_WebView2WindowsBridge_nativeSetCornerRadius(
    JNIEnv *, jclass, jlong handle, jfloat radius) {
    place(handle, [radius](WebView *v) { v->cornerRadiusPx = radius < 0 ? 0 : radius; });
}

}  /* extern "C" */
