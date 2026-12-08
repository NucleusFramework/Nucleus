/*
 * The parent window side: one Host per HWND.
 *
 * - DirectComposition: a window accepts one target per topmost flag, so the views share one
 *   device + target + container visual. Creating a target per view made every WebView after
 *   the first fail (DCOMPOSITION_ERROR_WINDOW_ALREADY_COMPOSED) and the app abort.
 * - Input: a CompositionController has no HWND; the window's mouse messages are fed to it with
 *   SendMouseInput. The subclass goes through SetWindowSubclass: the SetWindowLongPtr chain it
 *   replaces could not be unwound out of order, so a foreign subclass installed after it left
 *   a dangling procedure that sent every message to DefWindowProc (Compose went deaf).
 *   Only the replays NativeView marks (NucleusTaoPointerReplay) are fed: the real message
 *   goes to Compose first, so content drawn over a view keeps its clicks.
 * - Cross-thread work arrives as a registered message to this window (webview_post).
 */
#include "webview_internal.h"

#include <commctrl.h>

#include <algorithm>
#include <unordered_map>

static const UINT_PTR kSubclassId = 0x4E57;  // "NW"

static std::unordered_map<HWND, Host *> g_hosts;  // UI thread only

UINT webview_invoke_message(void) {
    static UINT msg = RegisterWindowMessageW(L"NucleusWebViewInvoke");
    return msg;
}

static bool inside(WebView *v, int x, int y) {
    return x >= v->xPx && x < v->xPx + v->widthPx && y >= v->yPx && y < v->yPx + v->heightPx;
}

/* The topmost view under (x, y), ready or not: a view still coming up (or that failed)
 * owns its pixels too. */
static WebView *hitTest(Host *host, int x, int y) {
    for (auto it = host->views.rbegin(); it != host->views.rend(); ++it) {
        if (inside(*it, x, y)) return *it;
    }
    return nullptr;
}

/* Set by window-runtime's NativeView while it replays a pointer event Compose left
 * unconsumed onto this window (nucleus_tao_windows_native_view.c); Tao's own procedure
 * drops every mouse message that arrives under it. */
static bool isReplay(HWND hwnd) {
    return GetPropW(hwnd, L"NucleusTaoPointerReplay") != nullptr;
}

static void sendLeave(WebView *v) {
    if (!v->ready) return;
    POINT pt = {-1, -1};
    v->compController->SendMouseInput(COREWEBVIEW2_MOUSE_EVENT_KIND_LEAVE,
                                      COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS_NONE, 0, pt);
}

static LRESULT CALLBACK subclassProc(HWND hwnd, UINT msg, WPARAM w, LPARAM l, UINT_PTR, DWORD_PTR ref) {
    Host *host = reinterpret_cast<Host *>(ref);
    if (msg == webview_invoke_message()) {
        webview_run_invoke(l);
        return 0;
    }
    switch (msg) {
        case WM_MOUSEMOVE:
        case WM_LBUTTONDOWN: case WM_LBUTTONUP: case WM_LBUTTONDBLCLK:
        case WM_RBUTTONDOWN: case WM_RBUTTONUP: case WM_RBUTTONDBLCLK:
        case WM_MBUTTONDOWN: case WM_MBUTTONUP: case WM_MBUTTONDBLCLK:
        case WM_XBUTTONDOWN: case WM_XBUTTONUP: case WM_XBUTTONDBLCLK: {
            int x = GET_X_LPARAM(l);
            int y = GET_Y_LPARAM(l);
            if (!isReplay(hwnd)) {
                /* Compose hit-tests the real message first: content drawn over the view (the
                 * NativeView slot, a sibling) takes its clicks, and NativeView replays here,
                 * marked, only what Compose left unconsumed. Feeding WebView2 the raw message
                 * made every Compose overlay of a WebView deaf. The replay stops at the view's
                 * edge, so the raw move that leaves it tells the view. */
                if (msg == WM_MOUSEMOVE && !host->pressed && host->hovered && !inside(host->hovered, x, y)) {
                    sendLeave(host->hovered);
                    host->hovered = nullptr;
                }
                break;
            }
            WebView *v = host->pressed ? host->pressed : hitTest(host, x, y);
            WV_TRACE("mouse 0x%x at %d,%d -> view %lld", msg, x, y, v ? v->handle : 0LL);
            /* A replay nobody takes is dropped by Tao's own procedure (the mark). */
            if (!v || !v->ready) return 0;
            if (host->hovered && host->hovered != v) sendLeave(host->hovered);
            host->hovered = v;
            POINT pt = {x - v->xPx, y - v->yPx};
            UINT32 data = 0;
            if (msg == WM_XBUTTONDOWN || msg == WM_XBUTTONUP || msg == WM_XBUTTONDBLCLK) data = GET_XBUTTON_WPARAM(w);
            v->compController->SendMouseInput(
                static_cast<COREWEBVIEW2_MOUSE_EVENT_KIND>(msg),
                static_cast<COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS>(GET_KEYSTATE_WPARAM(w)), data, pt);
            WV_TRACE("  SendMouseInput done");
            if (msg == WM_LBUTTONDOWN || msg == WM_RBUTTONDOWN || msg == WM_MBUTTONDOWN || msg == WM_XBUTTONDOWN) {
                host->pressed = v;
                v->controller->MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC);
                WV_TRACE("  MoveFocus done");
            } else if (msg == WM_LBUTTONUP || msg == WM_RBUTTONUP || msg == WM_MBUTTONUP || msg == WM_XBUTTONUP) {
                host->pressed = nullptr;
            }
            return 0;
        }
        case WM_MOUSEWHEEL:
        case WM_MOUSEHWHEEL: {
            if (!isReplay(hwnd)) break;
            POINT pt = {GET_X_LPARAM(l), GET_Y_LPARAM(l)};
            ScreenToClient(hwnd, &pt);
            WebView *v = hitTest(host, pt.x, pt.y);
            if (!v || !v->ready) return 0;
            POINT local = {pt.x - v->xPx, pt.y - v->yPx};
            v->compController->SendMouseInput(
                static_cast<COREWEBVIEW2_MOUSE_EVENT_KIND>(msg),
                static_cast<COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS>(GET_KEYSTATE_WPARAM(w)),
                static_cast<UINT32>(GET_WHEEL_DELTA_WPARAM(w)), local);
            return 0;
        }
        case WM_MOUSELEAVE: {
            for (WebView *v : host->views) sendLeave(v);
            host->hovered = nullptr;
            break;
        }
        case WM_WINDOWPOSCHANGED:
        case WM_MOVE: {
            for (WebView *v : host->views) {
                if (v->ready) v->controller->NotifyParentWindowPositionChanged();
            }
            break;
        }
        case WM_SETCURSOR: {
            if (LOWORD(l) != HTCLIENT) break;
            POINT pt;
            if (!GetCursorPos(&pt)) break;
            ScreenToClient(hwnd, &pt);
            WebView *v = hitTest(host, pt.x, pt.y);
            if (!v || !v->ready || !v->cursor) break;
            SetCursor(v->cursor);
            return TRUE;
        }
        case WM_NCDESTROY: {
            /* The window goes before its views were released: close them now, the
             * Kotlin side finds the handles gone. */
            LRESULT r = DefSubclassProc(hwnd, msg, w, l);
            webview_close_all(host);
            return r;
        }
    }
    return DefSubclassProc(hwnd, msg, w, l);
}

Host *host_attach(WebView *view) {
    auto it = g_hosts.find(view->parent);
    Host *host = it == g_hosts.end() ? nullptr : it->second;
    if (!host) {
        host = new Host();
        host->hwnd = view->parent;
        if (FAILED(DCompositionCreateDevice(nullptr, IID_PPV_ARGS(&host->device))) ||
            FAILED(host->device->CreateTargetForHwnd(view->parent, TRUE, &host->target)) ||
            FAILED(host->device->CreateVisual(&host->container)) ||
            FAILED(host->target->SetRoot(host->container.Get())) ||
            !SetWindowSubclass(view->parent, subclassProc, kSubclassId, reinterpret_cast<DWORD_PTR>(host))) {
            delete host;
            return nullptr;
        }
        g_hosts[view->parent] = host;
    }
    host->views.push_back(view);
    view->host = host;
    return host;
}

void host_detach(WebView *view) {
    Host *host = view->host;
    if (!host) return;
    view->host = nullptr;
    if (host->pressed == view) host->pressed = nullptr;
    if (host->hovered == view) host->hovered = nullptr;
    host->views.erase(std::remove(host->views.begin(), host->views.end(), view), host->views.end());
    if (view->visual) {
        host->container->RemoveVisual(view->visual.Get());
        host->device->Commit();
    }
    if (!host->views.empty()) return;
    if (IsWindow(host->hwnd)) RemoveWindowSubclass(host->hwnd, subclassProc, kSubclassId);
    host->target->SetRoot(nullptr);
    host->device->Commit();
    g_hosts.erase(host->hwnd);
    delete host;
}

void host_commit(Host *host) {
    if (host && host->device) host->device->Commit();
}

static void applyClip(WebView *v) {
    if (!v->visual || !v->host) return;
    if (v->cornerRadiusPx <= 0.0f) {
        v->visual->SetClip(static_cast<IDCompositionClip *>(nullptr));
        return;
    }
    ComPtr<IDCompositionRectangleClip> clip;
    if (FAILED(v->host->device->CreateRectangleClip(&clip))) return;
    float w = static_cast<float>(v->widthPx);
    float h = static_cast<float>(v->heightPx);
    float r = v->cornerRadiusPx;
    float cap = (w < h ? w : h) * 0.5f;
    if (r > cap) r = cap;
    clip->SetLeft(0.0f);
    clip->SetTop(0.0f);
    clip->SetRight(w);
    clip->SetBottom(h);
    clip->SetTopLeftRadiusX(r);
    clip->SetTopLeftRadiusY(r);
    clip->SetTopRightRadiusX(r);
    clip->SetTopRightRadiusY(r);
    clip->SetBottomLeftRadiusX(r);
    clip->SetBottomLeftRadiusY(r);
    clip->SetBottomRightRadiusX(r);
    clip->SetBottomRightRadiusY(r);
    v->visual->SetClip(clip.Get());
}

void host_apply_bounds(WebView *v) {
    if (!v->ready) return;
    /* The position matters too: WebView2 places its own popups (<select>, tooltips)
     * from it. The content itself is drawn at the visual's offset. */
    RECT bounds = {v->xPx, v->yPx, v->xPx + v->widthPx, v->yPx + v->heightPx};
    v->controller->put_Bounds(bounds);
    v->visual->SetOffsetX(static_cast<float>(v->xPx));
    v->visual->SetOffsetY(static_cast<float>(v->yPx));
    applyClip(v);
    host_commit(v->host);
    v->controller->NotifyParentWindowPositionChanged();
}
