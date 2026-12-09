/**
 * JNI bridge: renderer for the Tao backend on Windows.
 *
 * Single backend: EGL / ANGLE — OpenGL ES translated to Direct3D 11 by ANGLE
 * (libEGL.dll + libGLESv2.dll, shipped alongside this DLL). D3D11 has a
 * guaranteed WARP software fallback, so it works on RDP sessions, VMs and
 * driverless machines. Skia uses its GL backend — it assembles the GL
 * interface from the current ANGLE ES context via eglGetProcAddress
 * (DirectContext.makeGLWithInterface), exactly like the Skia ANGLE bots.
 *
 * The legacy WGL backend was removed once the NativeView overlay gained its
 * DirectComposition path (see nucleus_tao_windows_overlay_dcomp.cpp): D3D11
 * absorbs the driver variance WGL was exposed to, WARP covers the machines
 * WGL couldn't, and dropping it deleted the swap-thread present machinery
 * (ANGLE presents inline — a cross-thread present on ANGLE's shared
 * per-display D3D11 device deadlocks the global display lock).
 *
 * While the window overhangs the desktop, frames are also mirrored into a
 * DirectComposition visual over the render child (nucleus_tao_gl_mirror.cpp):
 * the blt present below is clipped at the desktop's edge, the visual is not,
 * and it steps aside while the window's size changes, when only the blt
 * present stays in step with the geometry. The copy is a glBlitFramebuffer
 * from the window surface's back buffer into an EGLImage over the mirror's
 * D3D11 texture, just before the swap. A window fully on-screen has no
 * mirror at all (swapWithMirror).
 *
 * The GL surface is NOT the Tao HWND itself: it is a borderless WS_CHILD
 * "render surface" HWND covering the client area, kept at the BOTTOM of the
 * sibling z-order so NativeView children (WebView, …) composite above the
 * Compose canvas. The child is transparent to input (WS_EX_TRANSPARENT +
 * HTTRANSPARENT): mouse, touch, OLE drag-and-drop all fall through to the
 * Tao HWND, whose subclass (nucleus_tao_windows_deco.c) keeps handling them.
 *
 * Sequence used by the JVM side:
 *   nativeAttach(hwnd)     → creates render-surface child + ES context
 *   nativeMakeCurrent(h)   → restores current context (defensive)
 *   nativeResize(h,w,h,s)  → resizes the child, stores dimensions for the
 *                            next BackendRenderTarget
 *   <Skia rendering>
 *   nativePresent(h)       → eglSwapBuffers
 *   nativePresentWithDamage(h, x, y, w, h)
 *                          → eglPostSubBufferNV (partial redraw, #755)
 *   nativeDetach(h)        → tear-down
 *
 * Linked libraries: gdi32.lib user32.lib kernel32.lib
 * (ANGLE is loaded dynamically via LoadLibrary — no import lib.)
 */

#include <jni.h>
#include <windows.h>

/* ANGLE EGL entry points are resolved at runtime via GetProcAddress; we only
 * need the Khronos typedefs and the ANGLE-specific platform constants, so we
 * suppress the prototypes (we never link libEGL). */
#define EGL_EGL_PROTOTYPES 0
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <EGL/eglext_angle.h>

#include "nucleus_tao_gl_mirror.h"

/* /NODEFAULTLIB support */
int _fltused = 0;

#pragma function(memset)
void *memset(void *dest, int c, size_t count) {
    unsigned char *p = (unsigned char *)dest;
    while (count--) *p++ = (unsigned char)c;
    return dest;
}

/* ================================================================== */
/*  ANGLE / EGL entry points (resolved from libEGL.dll at runtime)     */
/* ================================================================== */

typedef void (APIENTRY *PFN_glViewport)(int, int, int, int);
typedef void (APIENTRY *PFN_glClearColor)(float, float, float, float);
typedef void (APIENTRY *PFN_glClear)(unsigned int);
typedef void (APIENTRY *PFN_glDisable)(unsigned int);
typedef void (APIENTRY *PFN_glEnable)(unsigned int);
typedef unsigned char (APIENTRY *PFN_glIsEnabled)(unsigned int);
typedef void (APIENTRY *PFN_glGetIntegerv)(unsigned int, int *);
typedef void (APIENTRY *PFN_glGenFramebuffers)(int, unsigned int *);
typedef void (APIENTRY *PFN_glDeleteFramebuffers)(int, const unsigned int *);
typedef void (APIENTRY *PFN_glBindFramebuffer)(unsigned int, unsigned int);
typedef void (APIENTRY *PFN_glFramebufferTexture2D)(unsigned int, unsigned int, unsigned int, unsigned int, int);
typedef unsigned int (APIENTRY *PFN_glCheckFramebufferStatus)(unsigned int);
typedef void (APIENTRY *PFN_glGenTextures)(int, unsigned int *);
typedef void (APIENTRY *PFN_glDeleteTextures)(int, const unsigned int *);
typedef void (APIENTRY *PFN_glBindTexture)(unsigned int, unsigned int);
typedef void (APIENTRY *PFN_glBlitFramebuffer)(int, int, int, int, int, int, int, int, unsigned int, unsigned int);
typedef void (APIENTRY *PFN_glEGLImageTargetTexture2DOES)(unsigned int, void *);
typedef void (APIENTRY *PFN_glFlush)(void);

#define NUCLEUS_GL_TEXTURE_2D               0x0DE1u
#define NUCLEUS_GL_TEXTURE_BINDING_2D       0x8069u
#define NUCLEUS_GL_READ_FRAMEBUFFER         0x8CA8u
#define NUCLEUS_GL_DRAW_FRAMEBUFFER         0x8CA9u
#define NUCLEUS_GL_READ_FRAMEBUFFER_BINDING 0x8CAAu
#define NUCLEUS_GL_DRAW_FRAMEBUFFER_BINDING 0x8CA6u
#define NUCLEUS_GL_COLOR_ATTACHMENT0        0x8CE0u
#define NUCLEUS_GL_FRAMEBUFFER_COMPLETE     0x8CD5u
#define NUCLEUS_GL_NEAREST                  0x2600u

#define NUCLEUS_GL_COLOR_BUFFER_BIT 0x00004000u
#define NUCLEUS_GL_SCISSOR_TEST     0x0C11u

static HMODULE sLibEGL    = NULL;
static HMODULE sD3D11ForRecovery = NULL;
static HMODULE sLibGLESv2 = NULL;
static volatile BOOL eglLoaded    = FALSE;
static BOOL          eglAvailable = FALSE;

static PFNEGLGETERRORPROC              pEglGetError              = NULL;
static PFNEGLGETPROCADDRESSPROC        pEglGetProcAddress        = NULL;
static PFNEGLGETPLATFORMDISPLAYEXTPROC pEglGetPlatformDisplayEXT = NULL;
static PFNEGLGETDISPLAYPROC            pEglGetDisplay            = NULL;
static PFNEGLINITIALIZEPROC            pEglInitialize            = NULL;
static PFNEGLTERMINATEPROC             pEglTerminate             = NULL;
static PFNEGLRELEASETHREADPROC         pEglReleaseThread         = NULL;
static PFNEGLBINDAPIPROC               pEglBindAPI               = NULL;
static PFNEGLCHOOSECONFIGPROC          pEglChooseConfig          = NULL;
static PFNEGLCREATEWINDOWSURFACEPROC   pEglCreateWindowSurface   = NULL;
static PFNEGLCREATECONTEXTPROC         pEglCreateContext         = NULL;
static PFNEGLMAKECURRENTPROC           pEglMakeCurrent           = NULL;
static PFNEGLGETCURRENTCONTEXTPROC     pEglGetCurrentContext     = NULL;
static PFNEGLGETCURRENTSURFACEPROC     pEglGetCurrentSurface     = NULL;
static PFNEGLSWAPBUFFERSPROC           pEglSwapBuffers           = NULL;
static PFNEGLSWAPINTERVALPROC          pEglSwapInterval          = NULL;
static PFNEGLDESTROYCONTEXTPROC        pEglDestroyContext        = NULL;
static PFNEGLDESTROYSURFACEPROC        pEglDestroySurface        = NULL;
static PFNEGLQUERYSTRINGPROC           pEglQueryString           = NULL;
static PFNEGLQUERYSURFACEPROC          pEglQuerySurface          = NULL;
static PFNEGLSURFACEATTRIBPROC         pEglSurfaceAttrib         = NULL;
static PFNEGLGETCONFIGATTRIBPROC       pEglGetConfigAttrib       = NULL;
static PFN_glViewport                  pglViewport               = NULL;
static PFN_glClearColor                pglClearColor             = NULL;
static PFN_glClear                     pglClear                  = NULL;
static PFN_glDisable                   pglDisable                = NULL;
static PFN_glEnable                    pglEnable                 = NULL;
static PFN_glIsEnabled                 pglIsEnabled              = NULL;
static PFN_glGetIntegerv               pglGetIntegerv            = NULL;
static PFN_glGenFramebuffers           pglGenFramebuffers        = NULL;
static PFN_glDeleteFramebuffers        pglDeleteFramebuffers     = NULL;
static PFN_glBindFramebuffer           pglBindFramebuffer        = NULL;
static PFN_glFramebufferTexture2D      pglFramebufferTexture2D   = NULL;
static PFN_glCheckFramebufferStatus    pglCheckFramebufferStatus = NULL;
static PFN_glGenTextures               pglGenTextures            = NULL;
static PFN_glDeleteTextures            pglDeleteTextures         = NULL;
static PFN_glBindTexture               pglBindTexture            = NULL;
static PFN_glBlitFramebuffer           pglBlitFramebuffer        = NULL;
static PFN_glEGLImageTargetTexture2DOES pglEGLImageTargetTexture2DOES = NULL;
static PFN_glFlush                     pglFlush                  = NULL;
static PFNEGLCREATEIMAGEKHRPROC        pEglCreateImageKHR        = NULL;
static PFNEGLDESTROYIMAGEKHRPROC       pEglDestroyImageKHR       = NULL;
static PFNEGLQUERYDISPLAYATTRIBEXTPROC pEglQueryDisplayAttribEXT = NULL;
static PFNEGLQUERYDEVICEATTRIBEXTPROC  pEglQueryDeviceAttribEXT  = NULL;

/* The libGLESv2.dll beside libEGL: ANGLE's libEGL loads its GLES from its own
 * directory (by absolute path, at eglInitialize), and only that copy sees the
 * contexts libEGL makes current. A bare-name load could bind another copy
 * already in the process. Falls back to the bare name. No CRT here. */
static HMODULE loadGlesBesideEgl(HMODULE egl) {
    static const WCHAR kGles[] = L"libGLESv2.dll";
    WCHAR path[MAX_PATH];
    DWORD len = GetModuleFileNameW(egl, path, MAX_PATH);
    if (len > 0 && len < MAX_PATH) {
        DWORD dir = len;
        while (dir > 0 && path[dir - 1] != L'\\' && path[dir - 1] != L'/') dir--;
        if (dir > 0 && dir + sizeof(kGles) / sizeof(WCHAR) <= MAX_PATH) {
            for (DWORD i = 0; i < sizeof(kGles) / sizeof(WCHAR); i++) path[dir + i] = kGles[i];
            HMODULE gles = LoadLibraryW(path);
            if (gles) return gles;
        }
    }
    return LoadLibraryW(kGles);
}

static void loadEgl(void) {
    if (eglLoaded) return;
    eglLoaded = TRUE;

    /* The DLLs ship next to the other nucleus_tao_*.dll; the JVM side extracts
     * libEGL (with libGLESv2 beside it) and pre-loads it so it resolves by bare
     * name here. */
    sLibEGL = LoadLibraryW(L"libEGL.dll");
    if (!sLibEGL) return;
    sLibGLESv2 = loadGlesBesideEgl(sLibEGL);

    pEglGetError            = (PFNEGLGETERRORPROC)            GetProcAddress(sLibEGL, "eglGetError");
    pEglGetProcAddress      = (PFNEGLGETPROCADDRESSPROC)      GetProcAddress(sLibEGL, "eglGetProcAddress");
    pEglTerminate          = (PFNEGLTERMINATEPROC)         GetProcAddress(sLibEGL, "eglTerminate");
    pEglReleaseThread      = (PFNEGLRELEASETHREADPROC)     GetProcAddress(sLibEGL, "eglReleaseThread");
    pEglGetDisplay          = (PFNEGLGETDISPLAYPROC)          GetProcAddress(sLibEGL, "eglGetDisplay");
    pEglInitialize          = (PFNEGLINITIALIZEPROC)          GetProcAddress(sLibEGL, "eglInitialize");
    pEglBindAPI             = (PFNEGLBINDAPIPROC)             GetProcAddress(sLibEGL, "eglBindAPI");
    pEglChooseConfig        = (PFNEGLCHOOSECONFIGPROC)        GetProcAddress(sLibEGL, "eglChooseConfig");
    pEglCreateWindowSurface = (PFNEGLCREATEWINDOWSURFACEPROC) GetProcAddress(sLibEGL, "eglCreateWindowSurface");
    pEglCreateContext       = (PFNEGLCREATECONTEXTPROC)       GetProcAddress(sLibEGL, "eglCreateContext");
    pEglMakeCurrent         = (PFNEGLMAKECURRENTPROC)         GetProcAddress(sLibEGL, "eglMakeCurrent");
    pEglGetCurrentContext   = (PFNEGLGETCURRENTCONTEXTPROC)   GetProcAddress(sLibEGL, "eglGetCurrentContext");
    pEglGetCurrentSurface   = (PFNEGLGETCURRENTSURFACEPROC)   GetProcAddress(sLibEGL, "eglGetCurrentSurface");
    pEglSwapBuffers         = (PFNEGLSWAPBUFFERSPROC)         GetProcAddress(sLibEGL, "eglSwapBuffers");
    pEglSwapInterval        = (PFNEGLSWAPINTERVALPROC)        GetProcAddress(sLibEGL, "eglSwapInterval");
    pEglDestroyContext      = (PFNEGLDESTROYCONTEXTPROC)      GetProcAddress(sLibEGL, "eglDestroyContext");
    pEglDestroySurface      = (PFNEGLDESTROYSURFACEPROC)      GetProcAddress(sLibEGL, "eglDestroySurface");
    pEglQueryString         = (PFNEGLQUERYSTRINGPROC)         GetProcAddress(sLibEGL, "eglQueryString");
    pEglQuerySurface        = (PFNEGLQUERYSURFACEPROC)        GetProcAddress(sLibEGL, "eglQuerySurface");
    pEglSurfaceAttrib       = (PFNEGLSURFACEATTRIBPROC)       GetProcAddress(sLibEGL, "eglSurfaceAttrib");
    pEglGetConfigAttrib     = (PFNEGLGETCONFIGATTRIBPROC)     GetProcAddress(sLibEGL, "eglGetConfigAttrib");

    pEglGetPlatformDisplayEXT = (PFNEGLGETPLATFORMDISPLAYEXTPROC)
        GetProcAddress(sLibEGL, "eglGetPlatformDisplayEXT");
    if (!pEglGetPlatformDisplayEXT && pEglGetProcAddress) {
        pEglGetPlatformDisplayEXT = (PFNEGLGETPLATFORMDISPLAYEXTPROC)
            pEglGetProcAddress("eglGetPlatformDisplayEXT");
    }

    if (sLibGLESv2) pglViewport = (PFN_glViewport) GetProcAddress(sLibGLESv2, "glViewport");
    if (!pglViewport && pEglGetProcAddress) pglViewport = (PFN_glViewport) pEglGetProcAddress("glViewport");
    if (sLibGLESv2) {
        pglClearColor = (PFN_glClearColor) GetProcAddress(sLibGLESv2, "glClearColor");
        pglClear      = (PFN_glClear)      GetProcAddress(sLibGLESv2, "glClear");
        pglDisable    = (PFN_glDisable)    GetProcAddress(sLibGLESv2, "glDisable");
    }
    if (pEglGetProcAddress) {
        if (!pglClearColor) pglClearColor = (PFN_glClearColor) pEglGetProcAddress("glClearColor");
        if (!pglClear)      pglClear      = (PFN_glClear)      pEglGetProcAddress("glClear");
        if (!pglDisable)    pglDisable    = (PFN_glDisable)    pEglGetProcAddress("glDisable");
#define NUCLEUS_LOAD_GL(var, type, name) var = (type) pEglGetProcAddress(name)
        NUCLEUS_LOAD_GL(pglEnable, PFN_glEnable, "glEnable");
        NUCLEUS_LOAD_GL(pglIsEnabled, PFN_glIsEnabled, "glIsEnabled");
        NUCLEUS_LOAD_GL(pglGetIntegerv, PFN_glGetIntegerv, "glGetIntegerv");
        NUCLEUS_LOAD_GL(pglGenFramebuffers, PFN_glGenFramebuffers, "glGenFramebuffers");
        NUCLEUS_LOAD_GL(pglDeleteFramebuffers, PFN_glDeleteFramebuffers, "glDeleteFramebuffers");
        NUCLEUS_LOAD_GL(pglBindFramebuffer, PFN_glBindFramebuffer, "glBindFramebuffer");
        NUCLEUS_LOAD_GL(pglFramebufferTexture2D, PFN_glFramebufferTexture2D, "glFramebufferTexture2D");
        NUCLEUS_LOAD_GL(pglCheckFramebufferStatus, PFN_glCheckFramebufferStatus, "glCheckFramebufferStatus");
        NUCLEUS_LOAD_GL(pglGenTextures, PFN_glGenTextures, "glGenTextures");
        NUCLEUS_LOAD_GL(pglDeleteTextures, PFN_glDeleteTextures, "glDeleteTextures");
        NUCLEUS_LOAD_GL(pglBindTexture, PFN_glBindTexture, "glBindTexture");
        NUCLEUS_LOAD_GL(pglBlitFramebuffer, PFN_glBlitFramebuffer, "glBlitFramebuffer");
        NUCLEUS_LOAD_GL(pglEGLImageTargetTexture2DOES, PFN_glEGLImageTargetTexture2DOES, "glEGLImageTargetTexture2DOES");
        NUCLEUS_LOAD_GL(pglFlush, PFN_glFlush, "glFlush");
        NUCLEUS_LOAD_GL(pEglCreateImageKHR, PFNEGLCREATEIMAGEKHRPROC, "eglCreateImageKHR");
        NUCLEUS_LOAD_GL(pEglDestroyImageKHR, PFNEGLDESTROYIMAGEKHRPROC, "eglDestroyImageKHR");
        NUCLEUS_LOAD_GL(pEglQueryDisplayAttribEXT, PFNEGLQUERYDISPLAYATTRIBEXTPROC, "eglQueryDisplayAttribEXT");
        NUCLEUS_LOAD_GL(pEglQueryDeviceAttribEXT, PFNEGLQUERYDEVICEATTRIBEXTPROC, "eglQueryDeviceAttribEXT");
#undef NUCLEUS_LOAD_GL
    }

    eglAvailable = (pEglGetError && pEglInitialize && pEglChooseConfig && pEglCreateContext &&
                    pEglCreateWindowSurface && pEglMakeCurrent && pEglSwapBuffers &&
                    pEglDestroyContext && pEglDestroySurface);
}

/* Skia GrGLGetProc trampoline. The default DirectContext.makeGL() assembles
 * its GL interface via WGL (wglGetProcAddress + opengl32) and therefore fails
 * under an ANGLE context. Skia's DirectContext.makeGLWithInterface() instead
 * takes a GrGLAssembledInterface built from this getProc, which resolves names
 * through ANGLE's eglGetProcAddress (it returns core ES entry points too) —
 * the same mechanism Skiko uses for its ANGLE backend. The JVM passes the
 * address of this function to GLAssembledInterface.createFromNativePointers. */
typedef void (*NucleusGLFuncPtr)(void);
static NucleusGLFuncPtr nucleus_tao_egl_get_proc(void *ctx, const char *name) {
    (void)ctx;
    if (!pEglGetProcAddress) return NULL;
    return (NucleusGLFuncPtr) pEglGetProcAddress(name);
}

/* ================================================================== */
/*  Attachment record                                                  */
/* ================================================================== */

typedef struct {
    HWND  hwnd;        /* Tao top-level window (input, decoration) */
    HWND  surfaceHwnd; /* render-surface child */
    EGLDisplay eglDisplay;
    EGLSurface eglSurface;
    EGLContext eglContext;
    EGLConfig  eglConfig;
    int   widthPx;
    int   heightPx;
    float scale;

    /* Frame mirror (see the file header); NULL when off or unavailable. */
    NucleusTaoMirror *mirror;
    ID3D11Texture2D  *mirrorTexture; /* the texture the GL side below wraps */
    EGLImageKHR       mirrorImage;
    unsigned int      mirrorGlTexture;
    unsigned int      mirrorFbo;
    int               mirrorW;
    int               mirrorH;
    BOOL              mirrorAllowed;   /* opaque window (JVM side decides) */
    BOOL              mirrorBroken;    /* a mirror step failed on this window: never retried */
    RECT              overhangRect;    /* window rect overhangCached was computed for */
    BOOL              overhangCached;
    BOOL              presentedClipped; /* the last swap's blt present lost its off-screen part */
    /* Partial redraw (#755). ANGLE's D3D11 window surface renders into an
     * offscreen texture that it copies into the swap chain at present, so
     * with EGL_BUFFER_PRESERVED the default framebuffer always holds the
     * previous frame; eglPostSubBufferNV copies only the damaged rectangle
     * and presents it as the DXGI dirty rect (Present1). Either missing ⇒
     * every frame is a full repaint. */
    PFNEGLPOSTSUBBUFFERNVPROC postSubBuffer;
    int   preserved;
} GlAttachment;

/* ================================================================== */
/*  Render-surface child window                                        */
/* ================================================================== */

static const wchar_t *kSurfaceClassName = L"NucleusTaoGlSurface";
static volatile LONG sSurfaceClassRegistered = 0;

static LRESULT CALLBACK surfaceWndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    switch (msg) {
    case WM_NCHITTEST:
        /* Transparent to every hit test: mouse, touch (WM_POINTER) and
         * WindowFromPoint (OLE drag-and-drop) all resolve to the Tao
         * parent, whose deco subclass owns input handling. */
        return HTTRANSPARENT;
    case WM_ERASEBKGND:
        /* GL owns every pixel. The themed startup fill stays on the parent
         * (deco WM_ERASEBKGND); without WS_CLIPCHILDREN it covers this
         * child's area too until the first eglSwapBuffers. */
        return 1;
    case WM_PAINT: {
        /* EGL draws outside WM_PAINT. Still complete the paint cycle:
         * ValidateRect can leave an empty-but-pending update on a visible
         * child of a hidden layered window, causing an endless WM_PAINT loop. */
        PAINTSTRUCT paint;
        BeginPaint(hwnd, &paint);
        EndPaint(hwnd, &paint);
        return 0;
    }
    case WM_TIMER:
        if (wParam == NUCLEUS_TAO_MIRROR_TIMER_ID) {
            GlAttachment *att = (GlAttachment *)GetWindowLongPtrW(hwnd, GWLP_USERDATA);
            if (att && att->mirror) {
                nucleus_tao_mirror_timer(att->mirror);
            } else {
                KillTimer(hwnd, NUCLEUS_TAO_MIRROR_TIMER_ID);
            }
            return 0;
        }
        break;
    default:
        break;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

static void ensureSurfaceClassRegistered(void) {
    if (InterlockedCompareExchange(&sSurfaceClassRegistered, 1, 0) != 0) return;
    WNDCLASSW wc;
    memset(&wc, 0, sizeof(wc));
    /* CS_OWNDC: GetDC(hwnd) returns a stable HDC for the window's
     * lifetime. EGL binds the surface to the HWND, but a stable DC keeps
     * DWM/driver interactions predictable for a long-lived GL child. */
    wc.style = CS_OWNDC;
    wc.lpfnWndProc = surfaceWndProc;
    wc.hInstance = GetModuleHandleW(NULL);
    wc.lpszClassName = kSurfaceClassName;
    wc.hbrBackground = NULL;
    RegisterClassW(&wc);
}

/* Creates the render-surface child covering the parent's current client
 * area. Returns NULL on failure. */
static HWND createRenderSurface(HWND parent) {
    ensureSurfaceClassRegistered();

    RECT rc;
    if (!GetClientRect(parent, &rc)) { rc.right = 1; rc.bottom = 1; }
    int w = (int)(rc.right - rc.left); if (w < 1) w = 1;
    int h = (int)(rc.bottom - rc.top); if (h < 1) h = 1;

    HWND surface = CreateWindowExW(
        WS_EX_TRANSPARENT | WS_EX_NOPARENTNOTIFY,
        kSurfaceClassName, L"",
        WS_CHILD | WS_VISIBLE | WS_CLIPSIBLINGS,
        0, 0, w, h,
        parent, NULL, GetModuleHandleW(NULL), NULL);
    if (!surface) return NULL;

    /* Bottom of the sibling z-order: NativeView children (WebView, …)
     * attached later must composite above the Compose canvas. */
    SetWindowPos(surface, HWND_BOTTOM, 0, 0, 0, 0,
        SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
    return surface;
}

/* ================================================================== */
/*  Host EGL sharing                                                   */
/*                                                                     */
/*  Exported so the overlay+popup DLL (nucleus_tao_windows_native_view)*/
/*  can bind d3d-texture pbuffers against the host's display/context/  */
/*  config (see nucleus_tao_windows_overlay_dcomp.cpp). Resolved via   */
/*  GetProcAddress on this DLL.                                        */
/* ================================================================== */

/* Multi-host registry. Each TaoComposeSceneHostWindows attaches its own
 * EGLContext; the overlay/popup bridge (overlay_dcomp.cpp) borrows a host
 * context to bind its d3d-texture pbuffers. A single global trio is not
 * enough when more than one host coexists (a DecoratedDialog over a
 * DecoratedWindow): the dialog overwrites the global on attach and clears
 * it on detach, leaving the still-alive main window's popups with
 * EGL_NO_CONTEXT. Registered by HWND on nativeAttach, looked up by the
 * popup/overlay's parent host HWND (nucleus_tao_host_egl_for_hwnd).
 * Unbounded linked list (same pattern as overlay.c's sOwnerList) — a
 * fixed slot array would silently drop hosts past the cap.
 *
 * The headless bootstrap context (nativeEnsureHeadlessContext) lives in
 * its own statics, NOT the registry: it has no HWND, is never destroyed,
 * and must survive any window host's attach/detach cycle. Ownerless
 * (tray) panels resolve headless-first via the global accessors so they
 * never borrow a window context that a later nativeDetach destroys.
 *
 * All access runs on the single Tao event-loop thread; no lock needed. */
typedef struct HostEglEntry HostEglEntry;
struct HostEglEntry {
    HWND hwnd;
    EGLDisplay dpy;
    EGLContext ctx;
    EGLConfig  cfg;
    HostEglEntry *next;
};
static HostEglEntry *sHostEglList = NULL;

static EGLDisplay sHeadlessEglDisplay = EGL_NO_DISPLAY;
static EGLContext sHeadlessEglContext = EGL_NO_CONTEXT;
static EGLConfig  sHeadlessEglConfig  = NULL;
/* 1x1 pbuffer the headless context stays current on. Deliberately immortal,
 * like the context it backs: there is no headless teardown path (ownerless
 * panels rely on the trio outliving every window host), and destroying the
 * surface would leave the context bound to a dead draw target. Kept in a
 * static so the allocation is reachable and a future teardown can free it. */
static EGLSurface sHeadlessEglSurface = EGL_NO_SURFACE;

static void registerHostEgl(HWND hwnd, EGLDisplay dpy, EGLContext ctx, EGLConfig cfg) {
    if (!hwnd) {
        sHeadlessEglDisplay = dpy;
        sHeadlessEglContext = ctx;
        sHeadlessEglConfig = cfg;
        return;
    }
    for (HostEglEntry *e = sHostEglList; e; e = e->next) {
        if (e->hwnd == hwnd) {
            e->dpy = dpy; e->ctx = ctx; e->cfg = cfg;
            return;
        }
    }
    HostEglEntry *e = (HostEglEntry *)HeapAlloc(
        GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(HostEglEntry));
    if (!e) return;
    e->hwnd = hwnd;
    e->dpy = dpy; e->ctx = ctx; e->cfg = cfg;
    e->next = sHostEglList;
    sHostEglList = e;
}

static void unregisterHostEgl(HWND hwnd) {
    if (!hwnd) return;
    HostEglEntry **pp = &sHostEglList;
    while (*pp && (*pp)->hwnd != hwnd) pp = &(*pp)->next;
    if (*pp) {
        HostEglEntry *e = *pp;
        *pp = e->next;
        HeapFree(GetProcessHeap(), 0, e);
    }
}

/* Global fallback for ownerless (tray) panels: prefer the headless trio
 * — it is never destroyed, so a panel that binds it can't be orphaned by
 * a window host's nativeDetach. Fall back to any live window host. */
static void resolveFallbackEgl(EGLDisplay *dpy, EGLContext *ctx, EGLConfig *cfg) {
    if (sHeadlessEglContext != EGL_NO_CONTEXT) {
        *dpy = sHeadlessEglDisplay;
        *ctx = sHeadlessEglContext;
        *cfg = sHeadlessEglConfig;
        return;
    }
    if (sHostEglList) {
        *dpy = sHostEglList->dpy;
        *ctx = sHostEglList->ctx;
        *cfg = sHostEglList->cfg;
        return;
    }
    *dpy = EGL_NO_DISPLAY;
    *ctx = EGL_NO_CONTEXT;
    *cfg = NULL;
}

/* Historical values: 0 = WGL (removed), 1 = EGL/ANGLE. Kept exported so
 * the overlay DLL's backend probe stays a stable cross-DLL contract. */
__declspec(dllexport) int nucleus_tao_host_backend(void) {
    return 1;
}

__declspec(dllexport) void *nucleus_tao_host_egl_display(void) {
    EGLDisplay dpy; EGLContext ctx; EGLConfig cfg;
    resolveFallbackEgl(&dpy, &ctx, &cfg);
    return (void *)dpy;
}

__declspec(dllexport) void *nucleus_tao_host_egl_context(void) {
    EGLDisplay dpy; EGLContext ctx; EGLConfig cfg;
    resolveFallbackEgl(&dpy, &ctx, &cfg);
    return (void *)ctx;
}

__declspec(dllexport) void *nucleus_tao_host_egl_config(void) {
    EGLDisplay dpy; EGLContext ctx; EGLConfig cfg;
    resolveFallbackEgl(&dpy, &ctx, &cfg);
    return (void *)cfg;
}

/* Resolves the EGL trio registered for [hwnd] (the popup/overlay's parent
 * host window). Out-params are only written on a hit (return 1). Returns 0
 * when [hwnd] is NULL or not registered — callers fall back to the global
 * accessors (ownerless panel / headless context). */
__declspec(dllexport) int nucleus_tao_host_egl_for_hwnd(
    void *hwndVoid, void **dpyOut, void **ctxOut, void **cfgOut) {
    HWND hwnd = (HWND)hwndVoid;
    if (!hwnd) return 0;
    for (HostEglEntry *e = sHostEglList; e; e = e->next) {
        if (e->hwnd == hwnd) {
            if (dpyOut) *dpyOut = (void *)e->dpy;
            if (ctxOut) *ctxOut = (void *)e->ctx;
            if (cfgOut) *cfgOut = (void *)e->cfg;
            return 1;
        }
    }
    return 0;
}

/* Resolves an EGL entry point through the already-loaded libEGL.dll.
 * The overlay+popup DLL (overlay_dcomp.cpp) uses this instead of
 * loading/looking up libEGL itself, so all EGL resolution stays in one
 * place and works even where GetModuleHandleW("libEGL.dll") wouldn't
 * (name-mangled extraction). Returns NULL when ANGLE isn't loaded. */
/* Called by the deco subclass (nucleus_tao_windows_deco.c) from the Tao
 * window's WM_WINDOWPOSCHANGING when its size is about to change: the frame
 * mirror must be down before the new geometry reaches DWM. */
static void suspendMirrorFor(HWND hwnd);
__declspec(dllexport) void nucleus_tao_window_size_changing(void *hwnd) {
    suspendMirrorFor((HWND)hwnd);
}

__declspec(dllexport) void *nucleus_tao_host_egl_proc(const char *name) {
    if (sLibEGL) {
        void *p = (void *)GetProcAddress(sLibEGL, name);
        if (p) return p;
    }
    if (pEglGetProcAddress) return (void *)pEglGetProcAddress(name);
    return NULL;
}

BOOL WINAPI DllMain(HINSTANCE hinstDLL, DWORD fdwReason, LPVOID lpvReserved) {
    (void)hinstDLL; (void)fdwReason; (void)lpvReserved;
    return TRUE;
}

/* ================================================================== */
/*  Partial redraw (#755)                                              */
/* ================================================================== */

/* NUCLEUS_TAO_PARTIAL_REDRAW=0: the native kill switch next to the
 * nucleus.tao.partialRedraw system property. No CRT here (no getenv). */
static BOOL partialRedrawDisabledByEnv(void) {
    char value[8];
    DWORD n = GetEnvironmentVariableA("NUCLEUS_TAO_PARTIAL_REDRAW", value, sizeof(value));
    return n == 1 && value[0] == '0';
}

/* Whole-word match of [name] in a space-separated EGL extension string. */
static BOOL eglHasExtension(const char *exts, const char *name) {
    if (!exts || !name) return FALSE;
    const char *p = exts;
    while (*p) {
        while (*p == ' ') ++p;
        const char *n = name;
        const char *q = p;
        while (*n && *q == *n) { ++q; ++n; }
        if (*n == '\0' && (*q == ' ' || *q == '\0')) return TRUE;
        while (*p && *p != ' ') ++p;
    }
    return FALSE;
}

/* eglPostSubBufferNV, or NULL when the display lacks EGL_NV_post_sub_buffer
 * or partial redraw is switched off. */
static PFNEGLPOSTSUBBUFFERNVPROC resolvePostSubBuffer(EGLDisplay dpy) {
    if (partialRedrawDisabledByEnv() || !pEglQueryString || !pEglGetProcAddress) return NULL;
    if (!eglHasExtension(pEglQueryString(dpy, EGL_EXTENSIONS), "EGL_NV_post_sub_buffer")) return NULL;
    return (PFNEGLPOSTSUBBUFFERNVPROC) pEglGetProcAddress("eglPostSubBufferNV");
}

/* Asks for EGL_BUFFER_PRESERVED when [config] allows it; returns whether the
 * surface took it. */
static BOOL tryPreserve(EGLDisplay dpy, EGLConfig config, EGLSurface surface) {
    if (!pEglSurfaceAttrib || !pEglGetConfigAttrib || !pEglQuerySurface) return FALSE;
    EGLint types = 0;
    if (!pEglGetConfigAttrib(dpy, config, EGL_SURFACE_TYPE, &types)) return FALSE;
    if (!(types & EGL_SWAP_BEHAVIOR_PRESERVED_BIT)) return FALSE;
    if (!pEglSurfaceAttrib(dpy, surface, EGL_SWAP_BEHAVIOR, EGL_BUFFER_PRESERVED)) return FALSE;
    EGLint behavior = 0;
    return pEglQuerySurface(dpy, surface, EGL_SWAP_BEHAVIOR, &behavior) && behavior == EGL_BUFFER_PRESERVED;
}

/* ================================================================== */
/*  EGL / ANGLE attach                                                 */
/* ================================================================== */

/* Asks ANGLE for a Direct3D-11 display of the given device type
 * (hardware adapter, or WARP software rasteriser). */
static EGLDisplay angleD3D11Display(EGLint deviceType) {
    const EGLint attribs[] = {
        EGL_PLATFORM_ANGLE_TYPE_ANGLE,        EGL_PLATFORM_ANGLE_TYPE_D3D11_ANGLE,
        EGL_PLATFORM_ANGLE_DEVICE_TYPE_ANGLE, deviceType,
        EGL_NONE
    };
    return pEglGetPlatformDisplayEXT(EGL_PLATFORM_ANGLE_ANGLE, EGL_DEFAULT_DISPLAY, attribs);
}

/* ================================================================== */
/*  Frame mirror (GL side)                                             */
/* ================================================================== */

/* Attachments with a mirror, for the deco hook (looked up by top-level HWND). */
#define MAX_MIRRORED 64
static GlAttachment *sMirrored[MAX_MIRRORED];

static void trackMirrored(GlAttachment *att, BOOL tracked) {
    int i;
    for (i = 0; i < MAX_MIRRORED; ++i) {
        if (tracked && sMirrored[i] == NULL) { sMirrored[i] = att; return; }
        if (!tracked && sMirrored[i] == att) { sMirrored[i] = NULL; return; }
    }
}

static void suspendMirrorFor(HWND hwnd) {
    int i;
    for (i = 0; i < MAX_MIRRORED; ++i) {
        GlAttachment *att = sMirrored[i];
        if (att && att->hwnd == hwnd && att->mirror) nucleus_tao_mirror_suspend(att->mirror);
    }
}

/* ANGLE's D3D11 device behind [dpy], or NULL. Not AddRef'd. */
static ID3D11Device *angleD3D11Device(EGLDisplay dpy) {
    EGLAttrib devAttr = 0, d3dAttr = 0;
    if (!pEglQueryDisplayAttribEXT || !pEglQueryDeviceAttribEXT ||
        !pEglQueryDisplayAttribEXT(dpy, EGL_DEVICE_EXT, &devAttr) ||
        !pEglQueryDeviceAttribEXT((EGLDeviceEXT)devAttr, EGL_D3D11_DEVICE_ANGLE, &d3dAttr)) {
        return NULL;
    }
    return (ID3D11Device *)d3dAttr;
}

static BOOL mirrorSupported(EGLDisplay dpy) {
    if (!nucleus_tao_mirror_available() ||
        !pEglCreateImageKHR || !pEglDestroyImageKHR || !pglEGLImageTargetTexture2DOES ||
        !pglBlitFramebuffer || !pglGenFramebuffers || !pglFramebufferTexture2D ||
        !pglGetIntegerv || !pglIsEnabled || !pglEnable || !pglFlush ||
        !pEglQueryDisplayAttribEXT || !pEglQueryDeviceAttribEXT || !pEglQueryString) {
        return FALSE;
    }
    /* EGL_ANGLE_image_d3d11_texture: an EGLImage over a D3D11 texture. */
    if (!eglHasExtension(pEglQueryString(dpy, EGL_EXTENSIONS), "EGL_ANGLE_image_d3d11_texture")) {
        return FALSE;
    }
    ID3D11Device *device = angleD3D11Device(dpy);
    return device && nucleus_tao_mirror_device_supported(device);
}

/* Drops the GL objects over the mirror texture. Context must be current. */
static void releaseMirrorGl(GlAttachment *att) {
    if (att->mirrorFbo) { pglDeleteFramebuffers(1, &att->mirrorFbo); att->mirrorFbo = 0; }
    if (att->mirrorGlTexture) { pglDeleteTextures(1, &att->mirrorGlTexture); att->mirrorGlTexture = 0; }
    if (att->mirrorImage) { pEglDestroyImageKHR(att->eglDisplay, att->mirrorImage); att->mirrorImage = NULL; }
    att->mirrorTexture = NULL;
    att->mirrorW = att->mirrorH = 0;
}

static void enableMirror(GlAttachment *att) {
    if (att->mirror || att->mirrorBroken) return;
    if (!mirrorSupported(att->eglDisplay)) {
        att->mirrorBroken = TRUE;
        return;
    }
    att->mirror = nucleus_tao_mirror_create(att->surfaceHwnd, angleD3D11Device(att->eglDisplay));
    if (att->mirror) {
        trackMirrored(att, TRUE);
    } else {
        att->mirrorBroken = TRUE;
    }
}

static void disableMirror(GlAttachment *att) {
    if (!att->mirror) return;
    releaseMirrorGl(att);
    trackMirrored(att, FALSE);
    nucleus_tao_mirror_destroy(att->mirror);
    att->mirror = NULL;
}

/* (Re)wraps the mirror texture for the current size in an EGLImage-backed GL
 * texture and an FBO. Restores the 2D texture binding it touches. */
static BOOL ensureMirrorGl(GlAttachment *att) {
    int w = att->widthPx, h = att->heightPx;
    ID3D11Texture2D *tex = nucleus_tao_mirror_texture(att->mirror, w, h);
    if (!tex) return FALSE;
    if (tex == att->mirrorTexture && att->mirrorFbo) return TRUE;
    releaseMirrorGl(att);

    const EGLint imageAttribs[] = { EGL_NONE };
    EGLImageKHR image = pEglCreateImageKHR(att->eglDisplay, EGL_NO_CONTEXT,
        EGL_D3D11_TEXTURE_ANGLE, (EGLClientBuffer)tex, imageAttribs);
    if (image == EGL_NO_IMAGE_KHR) return FALSE;
    att->mirrorImage = image;

    int savedTexture = 0, savedDraw = 0;
    pglGetIntegerv(NUCLEUS_GL_TEXTURE_BINDING_2D, &savedTexture);
    pglGetIntegerv(NUCLEUS_GL_DRAW_FRAMEBUFFER_BINDING, &savedDraw);
    pglGenTextures(1, &att->mirrorGlTexture);
    pglBindTexture(NUCLEUS_GL_TEXTURE_2D, att->mirrorGlTexture);
    pglEGLImageTargetTexture2DOES(NUCLEUS_GL_TEXTURE_2D, image);
    pglGenFramebuffers(1, &att->mirrorFbo);
    pglBindFramebuffer(NUCLEUS_GL_DRAW_FRAMEBUFFER, att->mirrorFbo);
    pglFramebufferTexture2D(NUCLEUS_GL_DRAW_FRAMEBUFFER, NUCLEUS_GL_COLOR_ATTACHMENT0,
        NUCLEUS_GL_TEXTURE_2D, att->mirrorGlTexture, 0);
    BOOL complete = pglCheckFramebufferStatus(NUCLEUS_GL_DRAW_FRAMEBUFFER) == NUCLEUS_GL_FRAMEBUFFER_COMPLETE;
    pglBindFramebuffer(NUCLEUS_GL_DRAW_FRAMEBUFFER, (unsigned int)savedDraw);
    pglBindTexture(NUCLEUS_GL_TEXTURE_2D, (unsigned int)savedTexture);
    if (!complete) {
        releaseMirrorGl(att);
        return FALSE;
    }
    att->mirrorTexture = tex;
    att->mirrorW = w;
    att->mirrorH = h;
    return TRUE;
}

/* Copies the window surface's back buffer (the frame about to be swapped)
 * into the mirror texture, rows flipped so the texture is top-down for D3D.
 * Every GL binding it changes is put back, so Skia's state cache holds.
 * Returns whether the mirror got the frame. */
static BOOL copyToMirror(GlAttachment *att) {
    if (!att->mirror || att->widthPx <= 0 || att->heightPx <= 0) return FALSE;
    if (!ensureMirrorGl(att)) {
        /* No EGLImage / FBO over the texture on this driver: stop trying. */
        att->mirrorBroken = TRUE;
        return FALSE;
    }
    int savedRead = 0, savedDraw = 0;
    pglGetIntegerv(NUCLEUS_GL_READ_FRAMEBUFFER_BINDING, &savedRead);
    pglGetIntegerv(NUCLEUS_GL_DRAW_FRAMEBUFFER_BINDING, &savedDraw);
    unsigned char scissor = pglIsEnabled(NUCLEUS_GL_SCISSOR_TEST);
    if (scissor) pglDisable(NUCLEUS_GL_SCISSOR_TEST);
    pglBindFramebuffer(NUCLEUS_GL_READ_FRAMEBUFFER, 0);
    pglBindFramebuffer(NUCLEUS_GL_DRAW_FRAMEBUFFER, att->mirrorFbo);
    int w = att->mirrorW, h = att->mirrorH;
    pglBlitFramebuffer(0, 0, w, h, 0, h, w, 0, NUCLEUS_GL_COLOR_BUFFER_BIT, NUCLEUS_GL_NEAREST);
    pglBindFramebuffer(NUCLEUS_GL_READ_FRAMEBUFFER, (unsigned int)savedRead);
    pglBindFramebuffer(NUCLEUS_GL_DRAW_FRAMEBUFFER, (unsigned int)savedDraw);
    if (scissor) pglEnable(NUCLEUS_GL_SCISSOR_TEST);
    /* The mirror's CopyResource joins ANGLE's immediate context after this. */
    pglFlush();
    return TRUE;
}

static BOOL CALLBACK sumMonitorArea(HMONITOR mon, HDC dc, LPRECT clipped, LPARAM area) {
    (void)mon; (void)dc;
    /* Monitors do not overlap, so the clipped parts add up. */
    *(LONGLONG *)area += (LONGLONG)(clipped->right - clipped->left) * (clipped->bottom - clipped->top);
    return TRUE;
}

/* Whether part of the Tao window lies outside every display — the only
 * state in which a blt present loses pixels (see the file header). Cached
 * per window rect: a frame of a window that has not moved costs one
 * GetWindowRect. */
static BOOL windowOverhangs(GlAttachment *att) {
    RECT rc;
    if (IsIconic(att->hwnd) || !GetWindowRect(att->hwnd, &rc)) return FALSE;
    if (EqualRect(&rc, &att->overhangRect)) return att->overhangCached;
    LONGLONG covered = 0;
    EnumDisplayMonitors(NULL, &rc, sumMonitorArea, (LPARAM)&covered);
    att->overhangRect = rc;
    att->overhangCached = covered < (LONGLONG)(rc.right - rc.left) * (rc.bottom - rc.top);
    return att->overhangCached;
}

/* Swaps the window surface, mirroring the frame while the window overhangs
 * the desktop. The mirror only exists for that: a window fully on-screen
 * gets every pixel through the blt present, so once one of its frames has
 * been swapped the mirror (texture, swapchain, DirectComposition target) is
 * released and the window costs what it did without it.
 *
 * [damage] (x, y, w, h, bottom-left origin) presents only that rectangle
 * (partial redraw, #755); NULL presents the whole surface. The mirror gets
 * the whole buffer either way: a partial frame's surface is preserved, so it
 * holds the complete frame. */
static EGLint swapWithMirror(GlAttachment *att, const EGLint *damage) {
    BOOL overhangs = windowOverhangs(att);
    att->presentedClipped = overhangs;
    BOOL wanted = att->mirrorAllowed && !att->mirrorBroken && overhangs;
    if (wanted && !att->mirror) enableMirror(att);
    BOOL mirrored = wanted && copyToMirror(att);
    BOOL presented = FALSE;
    if (damage && att->postSubBuffer) {
        presented = att->postSubBuffer(att->eglDisplay, att->eglSurface, damage[0], damage[1], damage[2], damage[3]);
        if (!presented && pEglGetError() == EGL_CONTEXT_LOST) return EGL_CONTEXT_LOST;
    }
    if (!presented && !pEglSwapBuffers(att->eglDisplay, att->eglSurface)) return pEglGetError();
    if (mirrored) {
        nucleus_tao_mirror_frame(att->mirror);
        if (nucleus_tao_mirror_failed(att->mirror)) {
            /* A DirectComposition / DXGI step failed: drop the mirror for good
             * rather than copying every frame into it (the JVM then goes back
             * to repainting on move, nativeNeedsRepaintOnMove). */
            att->mirrorBroken = TRUE;
            disableMirror(att);
        }
    } else if (att->mirror) {
        /* Not wanted any more — this frame reached DWM whole through the blt
         * present — or broken. */
        disableMirror(att);
    }
    return EGL_SUCCESS;
}

static GlAttachment *attachEgl(HWND hwnd, HWND surfaceHwnd) {
    loadEgl();
    if (!eglAvailable || !pEglGetPlatformDisplayEXT) return NULL;

    /* Try a hardware D3D11 adapter first; fall back to WARP (the software
     * D3D11 rasteriser available on RDP / VMs / driverless boxes). */
    const EGLint deviceTypes[] = {
        EGL_PLATFORM_ANGLE_DEVICE_TYPE_HARDWARE_ANGLE,
        EGL_PLATFORM_ANGLE_DEVICE_TYPE_D3D_WARP_ANGLE,
    };
    EGLDisplay dpy = EGL_NO_DISPLAY;
    EGLint major = 0, minor = 0;
    for (int i = 0; i < 2; ++i) {
        EGLDisplay d = angleD3D11Display(deviceTypes[i]);
        if (d != EGL_NO_DISPLAY && pEglInitialize(d, &major, &minor)) { dpy = d; break; }
    }
    if (dpy == EGL_NO_DISPLAY) return NULL;

    if (pEglBindAPI) pEglBindAPI(EGL_OPENGL_ES_API);

    /* Alpha 8 + stencil 8. Depth unused (Skia owns it).
     * EGL_PBUFFER_BIT: the DComp overlay path (overlay_dcomp.cpp) reuses
     * this exact config for its d3d-texture pbuffers — eglMakeCurrent
     * requires surface/context config compatibility. */
    const EGLint cfgAttribs[] = {
        EGL_SURFACE_TYPE,    EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE,    8,
        EGL_GREEN_SIZE,  8,
        EGL_BLUE_SIZE,   8,
        EGL_ALPHA_SIZE,  8,
        EGL_DEPTH_SIZE,  0,
        EGL_STENCIL_SIZE, 8,
        EGL_NONE
    };
    EGLConfig config = NULL;
    EGLint numConfig = 0;
    if (!pEglChooseConfig(dpy, cfgAttribs, &config, 1, &numConfig) || numConfig == 0) {
        return NULL;
    }

    const BOOL newSurfaceWindow = surfaceHwnd == NULL;
    if (newSurfaceWindow) surfaceHwnd = createRenderSurface(hwnd);
    if (!surfaceHwnd) return NULL;

    /* eglPostSubBufferNV only works on a surface created to allow it. */
    PFNEGLPOSTSUBBUFFERNVPROC postSubBuffer = resolvePostSubBuffer(dpy);
    const EGLint surfAttribs[] = {
        postSubBuffer ? EGL_POST_SUB_BUFFER_SUPPORTED_NV : EGL_NONE, EGL_TRUE,
        EGL_NONE
    };
    EGLSurface surface = pEglCreateWindowSurface(
        dpy, config, (EGLNativeWindowType)surfaceHwnd, surfAttribs);
    if (surface == EGL_NO_SURFACE) {
        if (newSurfaceWindow) DestroyWindow(surfaceHwnd);
        return NULL;
    }

    /* Request an ES 3 context (Skia prefers it); fall back to ES 2. */
    const EGLint ctxAttribs3[] = { EGL_CONTEXT_MAJOR_VERSION, 3, EGL_NONE };
    const EGLint ctxAttribs2[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    EGLContext ctx = pEglCreateContext(dpy, config, EGL_NO_CONTEXT, ctxAttribs3);
    if (ctx == EGL_NO_CONTEXT) {
        ctx = pEglCreateContext(dpy, config, EGL_NO_CONTEXT, ctxAttribs2);
    }
    if (ctx == EGL_NO_CONTEXT) {
        pEglDestroySurface(dpy, surface);
        if (newSurfaceWindow) DestroyWindow(surfaceHwnd);
        return NULL;
    }

    if (!pEglMakeCurrent(dpy, surface, surface, ctx)) {
        pEglDestroyContext(dpy, ctx);
        pEglDestroySurface(dpy, surface);
        if (newSurfaceWindow) DestroyWindow(surfaceHwnd);
        return NULL;
    }
    /* VSync ON: eglSwapBuffers paces the frame loop off the display
     * refresh, inline on the event-loop thread (no swap thread — see the
     * file header). */
    if (pEglSwapInterval) pEglSwapInterval(dpy, 1);

    GlAttachment *att = (GlAttachment *)HeapAlloc(
        GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(GlAttachment));
    if (!att) {
        pEglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        pEglDestroyContext(dpy, ctx);
        pEglDestroySurface(dpy, surface);
        if (newSurfaceWindow) DestroyWindow(surfaceHwnd);
        return NULL;
    }
    att->hwnd = hwnd;
    att->surfaceHwnd = surfaceHwnd;
    att->eglDisplay = dpy;
    att->eglSurface = surface;
    att->eglContext = ctx;
    att->eglConfig = config;
    att->scale = 1.0f;
    SetWindowLongPtrW(surfaceHwnd, GWLP_USERDATA, (LONG_PTR)att);
    if (postSubBuffer && tryPreserve(dpy, config, surface)) {
        att->postSubBuffer = postSubBuffer;
        att->preserved = 1;
    }

    registerHostEgl(hwnd, dpy, ctx, config);
    return att;
}

/* ================================================================== */
/*  JNI exports                                                        */
/*  Package: dev.nucleusframework.window.tao                           */
/*  Class:   NativeTaoGlBridge                                         */
/* ================================================================== */

JNIEXPORT jlong JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeAttach(
    JNIEnv *env, jclass clazz, jlong hwndLong, jlong surfaceLong)
{
    (void)env; (void)clazz;
    HWND hwnd = (HWND)(uintptr_t)hwndLong;
    HWND surface = (HWND)(uintptr_t)surfaceLong;
    if (!hwnd || !IsWindow(hwnd)) return 0;
    if (surface && GetParent(surface) != hwnd) return 0;
    return (jlong)(uintptr_t)attachEgl(hwnd, surface);
}

JNIEXPORT jlong JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeRenderSurfaceHandle(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    return att ? (jlong)(uintptr_t)att->surfaceHwnd : 0;
}

/* Address of the GrGLGetProc trampoline for ANGLE (see nucleus_tao_egl_get_proc).
 * Passed to GLAssembledInterface.createFromNativePointers as the fPtr. */
JNIEXPORT jlong JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeEglGetProcFn(
    JNIEnv *env, jclass clazz)
{
    (void)env; (void)clazz;
    return (jlong)(uintptr_t)&nucleus_tao_egl_get_proc;
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeDetach(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    if (!att) return;

    HWND hostHwnd = att->hwnd;
    /* The EGLDisplay is process-wide (shared with overlays); never
     * eglTerminate it here — just drop this window's context + surface. */
    /* The GL side of the mirror needs the context current to go. */
    pEglMakeCurrent(att->eglDisplay, att->eglSurface, att->eglSurface, att->eglContext);
    disableMirror(att);
    pEglMakeCurrent(att->eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    pEglDestroyContext(att->eglDisplay, att->eglContext);
    pEglDestroySurface(att->eglDisplay, att->eglSurface);
    if (IsWindow(att->surfaceHwnd)) DestroyWindow(att->surfaceHwnd);
    HeapFree(GetProcessHeap(), 0, att);
    /* Unregister after freeing att: recompute the global trio to a
     * still-alive host so sibling hosts' popups/overlays keep a live
     * context (a DecoratedDialog detaching must not wipe the main
     * window's). */
    unregisterHostEgl(hostHwnd);
}

/* Recovery runs between frames on the Tao event-loop thread. Refuse to
 * terminate a display still borrowed by an ownerless panel or an unknown host. */
JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeResetDisplay(
    JNIEnv *env, jclass clazz, jlongArray handles)
{
    (void)clazz;
    const jsize size = (*env)->GetArrayLength(env, handles);
    if (size == 0 || sHeadlessEglContext != EGL_NO_CONTEXT || !pEglTerminate || !pEglReleaseThread) {
        return JNI_FALSE;
    }

    /* DirectComposition can release old D3D11 objects asynchronously, after
     * ANGLE terminates the display and releases its reference to d3d11.dll. */
    if (!sD3D11ForRecovery) {
        sD3D11ForRecovery = LoadLibraryExW(L"d3d11.dll", NULL, LOAD_LIBRARY_SEARCH_SYSTEM32);
        if (!sD3D11ForRecovery) return JNI_FALSE;
    }

    jlong *values = (*env)->GetLongArrayElements(env, handles, NULL);
    if (!values) return JNI_FALSE;
    GlAttachment *first = (GlAttachment *)(uintptr_t)values[0];
    EGLDisplay display = first->eglDisplay;
    jboolean recovered = JNI_FALSE;
    jsize registered = 0;
    for (HostEglEntry *entry = sHostEglList; entry; entry = entry->next) {
        if (entry->dpy != display) goto done;
        ++registered;
    }
    if (registered != size) goto done;
    for (jsize i = 0; i < size; ++i) {
        GlAttachment *att = (GlAttachment *)(uintptr_t)values[i];
        if (att->eglDisplay != display) goto done;
    }

    /* Even if unbind is rejected on a lost display, release the thread's
     * EGL state before attempting to terminate the display. */
    pEglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (!pEglReleaseThread() || !pEglTerminate(display)) goto done;

    for (jsize i = 0; i < size; ++i) {
        GlAttachment *att = (GlAttachment *)(uintptr_t)values[i];
        if (att->mirror) {
            trackMirrored(att, FALSE);
            nucleus_tao_mirror_destroy(att->mirror);
        }
        unregisterHostEgl(att->hwnd);
        /* Keep the input HWND and its subclasses alive across recovery. */
        SetWindowLongPtrW(att->surfaceHwnd, GWLP_USERDATA, 0);
        HeapFree(GetProcessHeap(), 0, att);
    }
    recovered = JNI_TRUE;

done:
    (*env)->ReleaseLongArrayElements(env, handles, values, JNI_ABORT);
    return recovered;
}

JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeMakeCurrent(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    if (!att) return EGL_BAD_PARAMETER;
    return pEglMakeCurrent(att->eglDisplay, att->eglSurface, att->eglSurface, att->eglContext)
        ? EGL_SUCCESS : pEglGetError();
}

/* Re-binds the host's context and window surface when something else is
 * current on this thread — another context, a pbuffer, or nothing at all.
 * Returns JNI_TRUE when it had to, i.e. when GL calls issued since the last
 * bind may have gone elsewhere (see TaoComposeSceneHostWindows.ensureHostCurrent). */
JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeEnsureCurrent(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    if (!att) return JNI_FALSE;
    if (pEglGetCurrentContext && pEglGetCurrentSurface &&
        pEglGetCurrentContext() == att->eglContext &&
        pEglGetCurrentSurface(EGL_DRAW) == att->eglSurface &&
        pEglGetCurrentSurface(EGL_READ) == att->eglSurface) {
        return JNI_FALSE;
    }
    pEglMakeCurrent(att->eglDisplay, att->eglSurface, att->eglSurface, att->eglContext);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeResize(
    JNIEnv *env, jclass clazz, jlong handle, jint widthPx, jint heightPx, jfloat scale)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    if (!att) return;
    BOOL sizeChanged = att->widthPx != (int)widthPx || att->heightPx != (int)heightPx;
    att->widthPx = (int)widthPx;
    att->heightPx = (int)heightPx;
    att->scale = scale;
    /* Keep the render-surface child glued to the client area. Runs in the
     * same event-dispatch turn as the parent's WM_SIZE (before the next
     * render), so the surface never lags the window visually. */
    if (att->surfaceHwnd != att->hwnd && IsWindow(att->surfaceHwnd)) {
        SetWindowPos(att->surfaceHwnd, NULL, 0, 0, att->widthPx, att->heightPx,
            SWP_NOZORDER | SWP_NOACTIVATE | SWP_DEFERERASE);
    }
    /* The ANGLE window surface tracks the HWND size automatically; the
     * explicit viewport keeps Skia surface creation in step. */
    pEglMakeCurrent(att->eglDisplay, att->eglSurface, att->eglSurface, att->eglContext);
    /* ANGLE only resizes its swap chain at the end of a present
     * (SurfaceD3D::swapRect -> checkForOutOfDateSwapChain): the frame drawn
     * right after a resize landed in the old-size buffer, everything past it
     * lost, and was presented that way. Posting one pixel of the current
     * buffer — what is already on screen — runs that check, so the next frame
     * is drawn at the new size (#755). An empty rectangle would not: EGL
     * returns before reaching the swap chain. */
    if (sizeChanged && att->postSubBuffer) {
        att->postSubBuffer(att->eglDisplay, att->eglSurface, 0, 0, 1, 1);
    }
    if (pglViewport) pglViewport(0, 0, att->widthPx, att->heightPx);
}

/* Presents one frame cleared to [argb]. Used by the fullscreen toggle right
 * after the child render surface is resized: DWM registers the HWND resize
 * immediately but the swapchain's first buffer at the new size only reaches
 * it at the next present — a composition falling into that gap shows the
 * uninitialized buffer (black). This sub-millisecond clear+present shrinks
 * the gap to ~1ms and colours it with the themed background. The caller
 * must resync Skia's GL state cache (resetGLAll) afterwards. */
JNIEXPORT void JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeClearPresent(
    JNIEnv *env, jclass clazz, jlong handle, jint argb)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    if (!att || !pglClearColor || !pglClear) return;
    pEglMakeCurrent(att->eglDisplay, att->eglSurface, att->eglSurface, att->eglContext);
    /* Skia can leave scissoring enabled; glClear honours it. */
    if (pglDisable) pglDisable(NUCLEUS_GL_SCISSOR_TEST);
    float a = (float)((argb >> 24) & 0xFF) / 255.0f;
    float r = (float)((argb >> 16) & 0xFF) / 255.0f;
    float g = (float)((argb >>  8) & 0xFF) / 255.0f;
    float b = (float)( argb        & 0xFF) / 255.0f;
    pglClearColor(r, g, b, a);
    pglClear(NUCLEUS_GL_COLOR_BUFFER_BIT);
    swapWithMirror(att, NULL);
}

JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativePresent(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    if (!att) return EGL_BAD_PARAMETER;
    /* Defensive re-make-current: an overlay/popup renderer may have left
     * its d3d-texture pbuffer bound on this thread (single shared
     * EGLContext, see overlay_dcomp.cpp). eglSwapBuffers requires the
     * surface to be current; re-binding when already current is an ANGLE
     * fast-path no-op. */
    if (!pEglMakeCurrent(att->eglDisplay, att->eglSurface, att->eglSurface, att->eglContext)) {
        return pEglGetError();
    }
    return swapWithMirror(att, NULL);
}

/* Turns the frame mirror on (opaque windows) or off (per-pixel alpha: the
 * visual would lay a translucent frame over the same frame below). */
JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeSetMirrorEnabled(
    JNIEnv *env, jclass clazz, jlong handle, jboolean enabled)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    if (!att) return JNI_FALSE;
    pEglMakeCurrent(att->eglDisplay, att->eglSurface, att->eglSurface, att->eglContext);
    att->mirrorAllowed = enabled ? TRUE : FALSE;
    if (!enabled) disableMirror(att);
    /* What can be known up front; a later DirectComposition failure latches
     * mirrorBroken, which nativeNeedsRepaintOnMove reports. */
    if (enabled && !mirrorSupported(att->eglDisplay)) att->mirrorBroken = TRUE;
    return (enabled && !att->mirrorBroken) ? JNI_TRUE : JNI_FALSE;
}

/* Whether a move must be answered with a frame. Without a working mirror,
 * always: the blt present is all DWM has, and it lost whatever was off-screen.
 * With one allocated, only when the window is fully on-screen again (its next
 * frame releases the mirror) or while the mirror is not shown yet over a
 * clipped present. A shown mirror moves with the window and already holds the
 * whole frame: a frame per move would block the event loop on the vsync swap
 * between two steps of the drag, which then falls to the refresh rate and
 * stutters (OffScreenPresentHeadfulCases). */
JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeNeedsRepaintOnMove(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    if (!att) return JNI_FALSE;
    if (att->mirror) {
        if (!windowOverhangs(att)) return JNI_TRUE;
        /* Born suspended, or down for a size change: until its settle timer
         * shows it, the blt content is all DWM has. */
        return (att->presentedClipped && !nucleus_tao_mirror_shown(att->mirror)) ? JNI_TRUE : JNI_FALSE;
    }
    /* No working mirror (per-pixel alpha, a driver without DirectComposition):
     * every move repaints, as it always has. */
    return (!att->mirrorAllowed || att->mirrorBroken) ? JNI_TRUE : JNI_FALSE;
}

/* Whether a frame mirror is currently allocated (the window overhangs the
 * desktop): the JVM presents a frame after a move so that one fully on-screen
 * can let it go (see swapWithMirror). */
JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeHasMirror(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    return (att && att->mirror) ? JNI_TRUE : JNI_FALSE;
}

/* Age of the back buffer the next frame renders into (#755): 1 when the
 * surface is preserved and presents sub-rectangles — the default framebuffer
 * then always holds the previous frame — else -1, partial redraw being
 * unavailable on this surface. */
JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeBufferAge(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    return att && att->postSubBuffer && att->preserved ? 1 : -1;
}

/* Presents only the (x, y, w, h) rectangle (#755), in surface pixels with a
 * bottom-left origin (the EGL convention): ANGLE copies that part of its
 * offscreen texture into the swap chain and hands it to DXGI as the dirty
 * rect. Falls back to a whole present without eglPostSubBufferNV. */
JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativePresentWithDamage(
    JNIEnv *env, jclass clazz, jlong handle, jint x, jint y, jint width, jint height)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    if (!att) return EGL_BAD_PARAMETER;
    /* See nativePresent. */
    if (!pEglMakeCurrent(att->eglDisplay, att->eglSurface, att->eglSurface, att->eglContext)) {
        return pEglGetError();
    }
    const EGLint damage[4] = { x, y, width, height };
    return swapWithMirror(att, width > 0 && height > 0 ? damage : NULL);
}

JNIEXPORT void JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeSetVSyncEnabled(
    JNIEnv *env, jclass clazz, jlong handle, jboolean enabled)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    if (!att || !pEglSwapInterval) return;
    /* eglSwapInterval applies to the draw surface of the current context, so
     * make our window surface current first (an overlay/popup renderer may have
     * left its pbuffer bound on this thread). interval 1 = pace on the display
     * refresh (default — keeps animations aligned to VBlank); interval 0 =
     * present immediately, set for the duration of the OS modal resize/move
     * loop so border-drag frames don't block on VBlank. */
    pEglMakeCurrent(att->eglDisplay, att->eglSurface, att->eglSurface, att->eglContext);
    pEglSwapInterval(att->eglDisplay, enabled ? 1 : 0);
}

JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeWidth(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    return att ? (jint)att->widthPx : 0;
}

JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeHeight(
    JNIEnv *env, jclass clazz, jlong handle)
{
    (void)env; (void)clazz;
    GlAttachment *att = (GlAttachment *)(uintptr_t)handle;
    return att ? (jint)att->heightPx : 0;
}

/* Headless bootstrap: creates the shared ANGLE display/config/context bound
 * to a 1x1 pbuffer when no window host has attached yet. Lets standalone
 * popup surfaces (overlay_dcomp) run in apps without any Tao window — e.g.
 * a tray-only app whose UI lives entirely in a transparent popup panel.
 * NOT thread-safe (check-then-init on the shared EGL statics): call only
 * from the Tao main thread, like every entry point touching the process
 * EGL context. */
JNIEXPORT jboolean JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoGlBridge_nativeEnsureHeadlessContext(
    JNIEnv *env, jclass clazz)
{
    (void)env; (void)clazz;
    /* Only the HEADLESS context short-circuits. A live window host is not
     * enough: its context dies with its nativeDetach, and an ownerless
     * panel that borrowed it would be left bound to a destroyed context.
     * The headless context is never destroyed, so ownerless panels always
     * get a stable trio (resolveFallbackEgl prefers it). */
    if (sHeadlessEglContext != EGL_NO_CONTEXT) return JNI_TRUE;
    loadEgl();
    if (!eglAvailable || !pEglGetPlatformDisplayEXT) return JNI_FALSE;

    const EGLint deviceTypes[] = {
        EGL_PLATFORM_ANGLE_DEVICE_TYPE_HARDWARE_ANGLE,
        EGL_PLATFORM_ANGLE_DEVICE_TYPE_D3D_WARP_ANGLE,
    };
    EGLDisplay dpy = EGL_NO_DISPLAY;
    EGLint major = 0, minor = 0;
    int i;
    for (i = 0; i < 2; ++i) {
        EGLDisplay d = angleD3D11Display(deviceTypes[i]);
        if (d != EGL_NO_DISPLAY && pEglInitialize(d, &major, &minor)) { dpy = d; break; }
    }
    if (dpy == EGL_NO_DISPLAY) return JNI_FALSE;
    if (pEglBindAPI) pEglBindAPI(EGL_OPENGL_ES_API);

    /* Same config attribs as attachEgl so overlay/popup pbuffers stay
     * config-compatible with this context. */
    const EGLint cfgAttribs[] = {
        EGL_SURFACE_TYPE,    EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE,    8,
        EGL_GREEN_SIZE,  8,
        EGL_BLUE_SIZE,   8,
        EGL_ALPHA_SIZE,  8,
        EGL_DEPTH_SIZE,  0,
        EGL_STENCIL_SIZE, 8,
        EGL_NONE
    };
    EGLConfig config = NULL;
    EGLint numConfig = 0;
    if (!pEglChooseConfig(dpy, cfgAttribs, &config, 1, &numConfig) || numConfig == 0) {
        return JNI_FALSE;
    }

    PFNEGLCREATEPBUFFERSURFACEPROC pCreatePbuffer =
        (PFNEGLCREATEPBUFFERSURFACEPROC)GetProcAddress(sLibEGL, "eglCreatePbufferSurface");
    if (!pCreatePbuffer) return JNI_FALSE;
    const EGLint pbAttribs[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };
    EGLSurface surface = pCreatePbuffer(dpy, config, pbAttribs);
    if (surface == EGL_NO_SURFACE) return JNI_FALSE;

    const EGLint ctxAttribs3[] = { EGL_CONTEXT_MAJOR_VERSION, 3, EGL_NONE };
    const EGLint ctxAttribs2[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    EGLContext ctx = pEglCreateContext(dpy, config, EGL_NO_CONTEXT, ctxAttribs3);
    if (ctx == EGL_NO_CONTEXT) {
        ctx = pEglCreateContext(dpy, config, EGL_NO_CONTEXT, ctxAttribs2);
    }
    if (ctx == EGL_NO_CONTEXT) {
        pEglDestroySurface(dpy, surface);
        return JNI_FALSE;
    }
    if (!pEglMakeCurrent(dpy, surface, surface, ctx)) {
        pEglDestroyContext(dpy, ctx);
        pEglDestroySurface(dpy, surface);
        return JNI_FALSE;
    }
    sHeadlessEglSurface = surface;
    /* No HWND (headless) — primes the global fallback only, not the
     * per-HWND registry. registerHostEgl(NULL,...) handles that branch. */
    registerHostEgl(NULL, dpy, ctx, config);
    return JNI_TRUE;
}
