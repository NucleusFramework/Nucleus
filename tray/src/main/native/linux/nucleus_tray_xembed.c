/*
 * nucleus_tray_xembed.c – XEmbed system tray fallback of the Linux tray (#988).
 * See nucleus_tray_xembed.h for the model.
 *
 * Protocol: freedesktop System Tray Protocol Specification 0.3 + XEmbed 0.5. The icon is a window
 * of ours that the tray (the selection owner of _NET_SYSTEM_TRAY_S<screen>) reparents into itself
 * after a SYSTEM_TRAY_REQUEST_DOCK; it maps it as _XEMBED_INFO asks. A tray that starts later
 * announces itself with a MANAGER client message on the root window; a tray that quits destroys
 * the icon or hands it back to the root (save-set), and the icon docks again into the next one.
 *
 * Drawing: the icon is painted with the tray's _NET_SYSTEM_TRAY_VISUAL when it offers a 32-bit
 * one (real transparency), else blended over the tray's background (ParentRelative). The menu and
 * the tooltip are override-redirect popups with a pointer + keyboard grab, text through Xft when
 * libXft is there, else an Xlib font set.
 *
 * X errors on this connection never reach the process-wide handler (GDK's, in a Tao app, or
 * Xlib's default, which exits): every error code is routed to a per-display wire converter that
 * drops it, and the I/O error exit handler only marks the connection broken (libX11 1.7+).
 */

#define _GNU_SOURCE
#include <dlfcn.h>
#include <math.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <X11/Xatom.h>
#include <X11/keysym.h>

#include "nucleus_tray_xembed.h"

#define SYSTEM_TRAY_REQUEST_DOCK 0
#define XEMBED_MAPPED            1
#define TOOLTIP_DELAY_MS         600
#define MAX_LEVELS               32
#define GRAB_ATTEMPTS            20
#define MENU_NAME                "NucleusTrayMenu"
#define TOOLTIP_NAME             "NucleusTrayTooltip"

/* Colors (0xRRGGBB): a light menu, a dark tooltip. */
#define C_BG       0xF7F7F7
#define C_FG       0x202020
#define C_HL       0x3B6FC4
#define C_HL_FG    0xFFFFFF
#define C_DISABLED 0x9C9C9C
#define C_SEP      0xD6D6D6
#define C_BORDER   0x8E8E8E
#define C_TIP_BG   0x2E2E2E
#define C_TIP_FG   0xF2F2F2

/* ========================================================================== */
/*  libX11 / libXft, dlopen'd                                                 */
/* ========================================================================== */

/* The parts of Xft's types we touch (Xft.h would drag in FreeType's headers). */
typedef struct { int ascent, descent, height, max_advance_width; void *charset; void *pattern; } xft_font;
typedef struct { unsigned short red, green, blue, alpha; } xrender_color;
typedef struct { unsigned long pixel; xrender_color color; } xft_color;
typedef struct { unsigned short width, height; short x, y, xOff, yOff; } xglyph_info;
typedef void xft_draw;

typedef Bool (*wire_error_fn)(Display *, XErrorEvent *, void *);
typedef void (*io_exit_fn)(Display *, void *);

static struct {
    int ok, xft;
    Status (*XInitThreads)(void);
    Display *(*XOpenDisplay)(const char *);
    int (*XCloseDisplay)(Display *);
    Atom (*XInternAtom)(Display *, const char *, Bool);
    Window (*XGetSelectionOwner)(Display *, Atom);
    Status (*XGetWindowAttributes)(Display *, Window, XWindowAttributes *);
    int (*XSelectInput)(Display *, Window, long);
    Window (*XCreateWindow)(Display *, Window, int, int, unsigned, unsigned, unsigned, int, unsigned,
                            Visual *, unsigned long, XSetWindowAttributes *);
    int (*XDestroyWindow)(Display *, Window);
    int (*XMapRaised)(Display *, Window);
    int (*XMoveResizeWindow)(Display *, Window, int, int, unsigned, unsigned);
    Status (*XSendEvent)(Display *, Window, Bool, long, XEvent *);
    int (*XFlush)(Display *);
    int (*XPending)(Display *);
    int (*XEventsQueued)(Display *, int);
    int (*XNextEvent)(Display *, XEvent *);
    int (*XChangeProperty)(Display *, Window, Atom, Atom, int, int, const unsigned char *, int);
    int (*XGetWindowProperty)(Display *, Window, Atom, long, long, Bool, Atom, Atom *, int *,
                              unsigned long *, unsigned long *, unsigned char **);
    int (*XFree)(void *);
    GC (*XCreateGC)(Display *, Drawable, unsigned long, XGCValues *);
    int (*XFreeGC)(Display *, GC);
    int (*XSetForeground)(Display *, GC, unsigned long);
    int (*XSetLineAttributes)(Display *, GC, unsigned, int, int, int);
    int (*XFillRectangle)(Display *, Drawable, GC, int, int, unsigned, unsigned);
    int (*XDrawRectangle)(Display *, Drawable, GC, int, int, unsigned, unsigned);
    int (*XDrawLine)(Display *, Drawable, GC, int, int, int, int);
    int (*XDrawLines)(Display *, Drawable, GC, XPoint *, int, int);
    int (*XFillPolygon)(Display *, Drawable, GC, XPoint *, int, int, int);
    Pixmap (*XCreatePixmap)(Display *, Drawable, unsigned, unsigned, unsigned);
    int (*XFreePixmap)(Display *, Pixmap);
    int (*XCopyArea)(Display *, Drawable, Drawable, GC, int, int, unsigned, unsigned, int, int);
    XImage *(*XCreateImage)(Display *, Visual *, unsigned, int, int, char *, unsigned, unsigned, int, int);
    int (*XPutImage)(Display *, Drawable, GC, XImage *, int, int, int, int, unsigned, unsigned);
    XImage *(*XGetImage)(Display *, Drawable, int, int, unsigned, unsigned, unsigned long, int);
    int (*XClearWindow)(Display *, Window);
    int (*XGrabPointer)(Display *, Window, Bool, unsigned, int, int, Window, Cursor, Time);
    int (*XUngrabPointer)(Display *, Time);
    int (*XGrabKeyboard)(Display *, Window, Bool, int, int, Time);
    int (*XUngrabKeyboard)(Display *, Time);
    KeySym (*XLookupKeysym)(XKeyEvent *, int);
    XVisualInfo *(*XGetVisualInfo)(Display *, long, XVisualInfo *, int *);
    Colormap (*XCreateColormap)(Display *, Window, Visual *, int);
    int (*XFreeColormap)(Display *, Colormap);
    char *(*XResourceManagerString)(Display *);
    Bool (*XTranslateCoordinates)(Display *, Window, Window, int, int, int *, int *, Window *);
    wire_error_fn (*XESetWireToError)(Display *, int, wire_error_fn);
    void (*XSetIOErrorExitHandler)(Display *, io_exit_fn, void *);       /* libX11 1.7+, optional */
    XFontSet (*XCreateFontSet)(Display *, const char *, char ***, int *, char **);
    void (*XFreeFontSet)(Display *, XFontSet);
    void (*XFreeStringList)(char **);
    XFontSetExtents *(*XExtentsOfFontSet)(XFontSet);
    void (*Xutf8DrawString)(Display *, Drawable, XFontSet, GC, int, int, const char *, int);
    int (*Xutf8TextEscapement)(XFontSet, const char *, int);

    xft_font *(*XftFontOpenName)(Display *, int, const char *);
    void (*XftFontClose)(Display *, xft_font *);
    xft_draw *(*XftDrawCreate)(Display *, Drawable, Visual *, Colormap);
    void (*XftDrawDestroy)(xft_draw *);
    void (*XftDrawStringUtf8)(xft_draw *, const xft_color *, xft_font *, int, int, const unsigned char *, int);
    void (*XftTextExtentsUtf8)(Display *, xft_font *, const unsigned char *, int, xglyph_info *);
    Bool (*XftColorAllocValue)(Display *, Visual *, Colormap, const xrender_color *, xft_color *);
    void (*XftColorFree)(Display *, Visual *, Colormap, xft_color *);
} X;

static pthread_once_t g_x_once = PTHREAD_ONCE_INIT;

#define LOAD(lib, name) (*(void **)&X.name = dlsym(lib, #name))

static void load_x(void) {
    void *x11 = dlopen("libX11.so.6", RTLD_NOW | RTLD_LOCAL);
    if (!x11) return;
    int ok = 1;
    ok &= LOAD(x11, XInitThreads) != NULL;
    ok &= LOAD(x11, XOpenDisplay) != NULL;
    ok &= LOAD(x11, XCloseDisplay) != NULL;
    ok &= LOAD(x11, XInternAtom) != NULL;
    ok &= LOAD(x11, XGetSelectionOwner) != NULL;
    ok &= LOAD(x11, XGetWindowAttributes) != NULL;
    ok &= LOAD(x11, XSelectInput) != NULL;
    ok &= LOAD(x11, XCreateWindow) != NULL;
    ok &= LOAD(x11, XDestroyWindow) != NULL;
    ok &= LOAD(x11, XMapRaised) != NULL;
    ok &= LOAD(x11, XMoveResizeWindow) != NULL;
    ok &= LOAD(x11, XSendEvent) != NULL;
    ok &= LOAD(x11, XFlush) != NULL;
    ok &= LOAD(x11, XPending) != NULL;
    ok &= LOAD(x11, XEventsQueued) != NULL;
    ok &= LOAD(x11, XNextEvent) != NULL;
    ok &= LOAD(x11, XChangeProperty) != NULL;
    ok &= LOAD(x11, XGetWindowProperty) != NULL;
    ok &= LOAD(x11, XFree) != NULL;
    ok &= LOAD(x11, XCreateGC) != NULL;
    ok &= LOAD(x11, XFreeGC) != NULL;
    ok &= LOAD(x11, XSetForeground) != NULL;
    ok &= LOAD(x11, XSetLineAttributes) != NULL;
    ok &= LOAD(x11, XFillRectangle) != NULL;
    ok &= LOAD(x11, XDrawRectangle) != NULL;
    ok &= LOAD(x11, XDrawLine) != NULL;
    ok &= LOAD(x11, XDrawLines) != NULL;
    ok &= LOAD(x11, XFillPolygon) != NULL;
    ok &= LOAD(x11, XCreatePixmap) != NULL;
    ok &= LOAD(x11, XFreePixmap) != NULL;
    ok &= LOAD(x11, XCopyArea) != NULL;
    ok &= LOAD(x11, XCreateImage) != NULL;
    ok &= LOAD(x11, XPutImage) != NULL;
    ok &= LOAD(x11, XGetImage) != NULL;
    ok &= LOAD(x11, XClearWindow) != NULL;
    ok &= LOAD(x11, XGrabPointer) != NULL;
    ok &= LOAD(x11, XUngrabPointer) != NULL;
    ok &= LOAD(x11, XGrabKeyboard) != NULL;
    ok &= LOAD(x11, XUngrabKeyboard) != NULL;
    ok &= LOAD(x11, XLookupKeysym) != NULL;
    ok &= LOAD(x11, XGetVisualInfo) != NULL;
    ok &= LOAD(x11, XCreateColormap) != NULL;
    ok &= LOAD(x11, XFreeColormap) != NULL;
    ok &= LOAD(x11, XResourceManagerString) != NULL;
    ok &= LOAD(x11, XTranslateCoordinates) != NULL;
    ok &= LOAD(x11, XESetWireToError) != NULL;
    ok &= LOAD(x11, XCreateFontSet) != NULL;
    ok &= LOAD(x11, XFreeFontSet) != NULL;
    ok &= LOAD(x11, XFreeStringList) != NULL;
    ok &= LOAD(x11, XExtentsOfFontSet) != NULL;
    ok &= LOAD(x11, Xutf8DrawString) != NULL;
    ok &= LOAD(x11, Xutf8TextEscapement) != NULL;
    if (!ok) return;
    LOAD(x11, XSetIOErrorExitHandler);

    void *xft = dlopen("libXft.so.2", RTLD_NOW | RTLD_LOCAL);
    if (xft) {
        int fok = 1;
        fok &= LOAD(xft, XftFontOpenName) != NULL;
        fok &= LOAD(xft, XftFontClose) != NULL;
        fok &= LOAD(xft, XftDrawCreate) != NULL;
        fok &= LOAD(xft, XftDrawDestroy) != NULL;
        fok &= LOAD(xft, XftDrawStringUtf8) != NULL;
        fok &= LOAD(xft, XftTextExtentsUtf8) != NULL;
        fok &= LOAD(xft, XftColorAllocValue) != NULL;
        fok &= LOAD(xft, XftColorFree) != NULL;
        X.xft = fok;
    }
    /* Each tray uses its own connection on its own thread, next to whatever else the process does
     * with Xlib (GDK under Tao): Xlib's global state needs its locks. A no-op on libX11 1.8+. */
    X.XInitThreads();
    X.ok = 1;
}

/* ========================================================================== */
/*  State                                                                     */
/* ========================================================================== */

typedef struct { unsigned long mask; int shift, bits; } chan;

typedef struct {
    Window   win;
    int      x, y, w, h;
    int32_t  parent;       /* the entry whose children this level shows, 0 = the root menu */
    int      n;
    int32_t *ids;
    int     *row_y, *row_h;
    char   **keys;         /* shortcut hint per row, NULL = none */
    uint8_t **icons;       /* RGBA icon_px x icon_px per row, NULL = none */
    int      hover;        /* row, -1 = none */
    int      check_w, label_w, key_w, arrow_w;
} xe_level;

struct nt_xembed {
    nt_xembed_events ev;
    Display  *dpy;
    int       broken;
    int       screen;
    Window    root;
    Visual   *visual;
    int       depth;
    Colormap  cmap;
    int       sw, sh;
    chan      ch[3];
    char     *wm_class;
    int       wm_class_len;

    Atom a_sel, a_opcode, a_manager, a_xembed_info, a_tray_visual, a_pid, a_net_name, a_utf8,
         a_type, a_type_menu, a_type_tooltip;

    const nt_state *state;

    /* icon */
    Window    manager;
    Window    icon;
    int       embedded;
    int       visible;
    int       argb;
    Visual   *icon_visual;
    Colormap  icon_cmap;
    chan      icon_ch[3];
    GC        icon_gc;
    int       iw, ih;
    uint8_t  *scaled;
    int       scaled_size;
    uint64_t  scaled_hash;
    int       swallow_release;
    int       pointer_in;

    /* menu */
    xe_level  levels[MAX_LEVELS];
    int       nlevels;
    GC        gc;

    /* text */
    int       text_ready;
    double    scale;
    xft_font *font;
    XFontSet  fontset;
    int       ascent, descent;
    int       colors_ready;
    xft_color c_fg, c_hl_fg, c_disabled, c_tip_fg;

    /* tooltip */
    Window    tip;
    int       tip_w, tip_h;
    int64_t   tip_at;
};

static int64_t mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int S(nt_xembed *x, int v) { return (int)lround(v * x->scale); }

/* ---- errors ------------------------------------------------------------- */

static Bool drop_error(Display *d, XErrorEvent *e, void *wire) {
    (void)d; (void)e; (void)wire;
    return False; /* "not an error": never reaches the process-wide handler */
}

static void io_exit(Display *d, void *user) {
    (void)d;
    ((nt_xembed *)user)->broken = 1;
}

/* ---- pixels ------------------------------------------------------------- */

static void chan_init(chan *c, unsigned long mask) {
    c->mask = mask;
    c->shift = 0;
    c->bits = 0;
    if (!mask) return;
    while (!((mask >> c->shift) & 1)) c->shift++;
    while ((mask >> (c->shift + c->bits)) & 1) c->bits++;
}

static unsigned long chan_pack(const chan *c, unsigned v) {
    if (!c->mask) return 0;
    unsigned long p = c->bits >= 8 ? (unsigned long)v << (c->bits - 8) : (unsigned long)v >> (8 - c->bits);
    return (p << c->shift) & c->mask;
}

static unsigned chan_unpack(const chan *c, unsigned long px) {
    if (!c->mask || !c->bits) return 0;
    unsigned long v = (px & c->mask) >> c->shift;
    return c->bits >= 8 ? (unsigned)(v >> (c->bits - 8)) : (unsigned)((v * 255) / ((1ul << c->bits) - 1));
}

static unsigned long rgb(nt_xembed *x, unsigned rgb24) {
    return chan_pack(&x->ch[0], (rgb24 >> 16) & 0xFF) | chan_pack(&x->ch[1], (rgb24 >> 8) & 0xFF) |
           chan_pack(&x->ch[2], rgb24 & 0xFF);
}

static uint64_t fnv(const uint8_t *p, size_t n) {
    uint64_t h = 1469598103934665603ull;
    for (size_t i = 0; i < n; i++) h = (h ^ p[i]) * 1099511628211ull;
    return h ^ n;
}

/* ---- properties ---------------------------------------------------------- */

static void set_text(nt_xembed *x, Window w, const char *text) {
    int n = (int)strlen(text);
    X.XChangeProperty(x->dpy, w, x->a_net_name, x->a_utf8, 8, PropModeReplace, (const unsigned char *)text, n);
    X.XChangeProperty(x->dpy, w, XA_WM_NAME, XA_STRING, 8, PropModeReplace, (const unsigned char *)text, n);
}

static void set_common_props(nt_xembed *x, Window w) {
    long pid = (long)getpid();
    X.XChangeProperty(x->dpy, w, x->a_pid, XA_CARDINAL, 32, PropModeReplace, (unsigned char *)&pid, 1);
    X.XChangeProperty(x->dpy, w, XA_WM_CLASS, XA_STRING, 8, PropModeReplace,
                      (unsigned char *)x->wm_class, x->wm_class_len);
}

/* ========================================================================== */
/*  Text                                                                      */
/* ========================================================================== */

static double xft_dpi(nt_xembed *x) {
    const char *rm = X.XResourceManagerString(x->dpy);
    if (!rm) return 0;
    const char *p = strstr(rm, "Xft.dpi:");
    if (!p) return 0;
    return atof(p + 8);
}

static void xft_color_of(nt_xembed *x, unsigned rgb24, xft_color *out) {
    xrender_color c = {(unsigned short)(((rgb24 >> 16) & 0xFF) * 257), (unsigned short)(((rgb24 >> 8) & 0xFF) * 257),
                       (unsigned short)((rgb24 & 0xFF) * 257), 0xFFFF};
    if (!X.XftColorAllocValue(x->dpy, x->visual, x->cmap, &c, out)) memset(out, 0, sizeof(*out));
}

static void text_init(nt_xembed *x) {
    if (x->text_ready) return;
    x->text_ready = 1;
    double dpi = xft_dpi(x);
    x->scale = dpi > 0 ? dpi / 96.0 : 1.0;
    if (x->scale < 1) x->scale = 1;
    if (x->scale > 4) x->scale = 4;
    int px = S(x, 13);
    if (X.xft) {
        char name[64];
        snprintf(name, sizeof(name), "sans-serif:pixelsize=%d", px);
        x->font = X.XftFontOpenName(x->dpy, x->screen, name);
    }
    if (x->font) {
        x->ascent = x->font->ascent;
        x->descent = x->font->descent;
        xft_color_of(x, C_FG, &x->c_fg);
        xft_color_of(x, C_HL_FG, &x->c_hl_fg);
        xft_color_of(x, C_DISABLED, &x->c_disabled);
        xft_color_of(x, C_TIP_FG, &x->c_tip_fg);
        x->colors_ready = 1;
        return;
    }
    char pattern[160], **missing = NULL, *def = NULL;
    int nmissing = 0;
    snprintf(pattern, sizeof(pattern), "-*-*-medium-r-normal--%d-*-*-*-*-*-*-*,-*-*-*-*-*-*-%d-*-*-*-*-*-*-*,*", px, px);
    x->fontset = X.XCreateFontSet(x->dpy, pattern, &missing, &nmissing, &def);
    if (missing) X.XFreeStringList(missing);
    if (x->fontset) {
        XFontSetExtents *e = X.XExtentsOfFontSet(x->fontset);
        x->ascent = -e->max_logical_extent.y;
        x->descent = e->max_logical_extent.height - x->ascent;
    } else {
        x->ascent = S(x, 11);
        x->descent = S(x, 3);
    }
}

static int text_width(nt_xembed *x, const char *s) {
    if (!s || !*s) return 0;
    int n = (int)strlen(s);
    if (x->font) {
        xglyph_info g;
        X.XftTextExtentsUtf8(x->dpy, x->font, (const unsigned char *)s, n, &g);
        return g.xOff;
    }
    if (x->fontset) return X.Xutf8TextEscapement(x->fontset, s, n);
    return 0;
}

/* [color] is 0xRRGGBB; [xc] its Xft color. */
static void draw_text(nt_xembed *x, Drawable d, xft_draw *xd, GC gc, int px, int baseline, const char *s,
                      unsigned color, const xft_color *xc) {
    if (!s || !*s) return;
    int n = (int)strlen(s);
    if (x->font && xd) {
        X.XftDrawStringUtf8(xd, xc, x->font, px, baseline, (const unsigned char *)s, n);
    } else if (x->fontset) {
        X.XSetForeground(x->dpy, gc, rgb(x, color));
        X.Xutf8DrawString(x->dpy, d, x->fontset, gc, px, baseline, s, n);
    }
}

/* ========================================================================== */
/*  Tooltip                                                                   */
/* ========================================================================== */

static const char *tooltip_text(nt_xembed *x) {
    return (x->state && x->state->tooltip) ? x->state->tooltip : "";
}

static void tip_hide(nt_xembed *x) {
    x->tip_at = 0;
    if (x->tip) X.XDestroyWindow(x->dpy, x->tip);
    x->tip = None;
}

static void tip_draw(nt_xembed *x) {
    if (!x->tip) return;
    Pixmap pm = X.XCreatePixmap(x->dpy, x->tip, (unsigned)x->tip_w, (unsigned)x->tip_h, (unsigned)x->depth);
    X.XSetForeground(x->dpy, x->gc, rgb(x, C_TIP_BG));
    X.XFillRectangle(x->dpy, pm, x->gc, 0, 0, (unsigned)x->tip_w, (unsigned)x->tip_h);
    xft_draw *xd = x->font ? X.XftDrawCreate(x->dpy, pm, x->visual, x->cmap) : NULL;
    draw_text(x, pm, xd, x->gc, S(x, 6), S(x, 4) + x->ascent, tooltip_text(x), C_TIP_FG, &x->c_tip_fg);
    if (xd) X.XftDrawDestroy(xd);
    X.XCopyArea(x->dpy, pm, x->tip, x->gc, 0, 0, (unsigned)x->tip_w, (unsigned)x->tip_h, 0, 0);
    X.XFreePixmap(x->dpy, pm);
}

static Window popup_window(nt_xembed *x, int px, int py, int w, int h, const char *name, Atom type, long events) {
    XSetWindowAttributes a;
    memset(&a, 0, sizeof(a));
    a.override_redirect = True;
    a.save_under = True;
    a.background_pixel = rgb(x, C_BG);
    a.border_pixel = 0;
    a.event_mask = events;
    Window w_ = X.XCreateWindow(x->dpy, x->root, px, py, (unsigned)w, (unsigned)h, 0, x->depth, InputOutput,
                                x->visual, CWOverrideRedirect | CWSaveUnder | CWBackPixel | CWBorderPixel | CWEventMask,
                                &a);
    set_text(x, w_, name);
    set_common_props(x, w_);
    X.XChangeProperty(x->dpy, w_, x->a_type, XA_ATOM, 32, PropModeReplace, (unsigned char *)&type, 1);
    return w_;
}

/* The icon's box on the root window; 0 when it is not on screen. */
static int icon_box(nt_xembed *x, int *ix, int *iy) {
    Window child;
    if (!x->icon) return 0;
    return X.XTranslateCoordinates(x->dpy, x->icon, x->root, 0, 0, ix, iy, &child);
}

static void tip_show(nt_xembed *x) {
    tip_hide(x);
    const char *text = tooltip_text(x);
    int ix, iy;
    if (!*text || x->nlevels || !icon_box(x, &ix, &iy)) return;
    text_init(x);
    x->tip_w = text_width(x, text) + 2 * S(x, 6);
    x->tip_h = x->ascent + x->descent + 2 * S(x, 4);
    if (x->tip_w > x->sw) x->tip_w = x->sw;
    int px = ix + x->iw / 2 - x->tip_w / 2;
    int py = iy + x->ih / 2 < x->sh / 2 ? iy + x->ih + S(x, 4) : iy - x->tip_h - S(x, 4);
    if (px + x->tip_w > x->sw) px = x->sw - x->tip_w;
    if (px < 0) px = 0;
    if (py < 0) py = 0;
    x->tip = popup_window(x, px, py, x->tip_w, x->tip_h, TOOLTIP_NAME, x->a_type_tooltip, ExposureMask);
    X.XMapRaised(x->dpy, x->tip);
}

/* ========================================================================== */
/*  Menu                                                                      */
/* ========================================================================== */

static int selectable(const nt_item *it) {
    return it && !(it->flags & (NT_SEPARATOR | NT_DISABLED));
}

static int openable(const nt_item *it) {
    return selectable(it) && (it->flags & NT_SUBMENU) && it->first_child;
}

static void level_free(nt_xembed *x, xe_level *l) {
    if (l->win) X.XDestroyWindow(x->dpy, l->win);
    for (int i = 0; i < l->n; i++) {
        free(l->keys ? l->keys[i] : NULL);
        free(l->icons ? l->icons[i] : NULL);
    }
    free(l->ids);
    free(l->row_y);
    free(l->row_h);
    free(l->keys);
    free(l->icons);
    memset(l, 0, sizeof(*l));
}

static void close_from(nt_xembed *x, int level) {
    while (x->nlevels > level) level_free(x, &x->levels[--x->nlevels]);
}

static void menu_close(nt_xembed *x) {
    if (!x->nlevels) return;
    close_from(x, 0);
    X.XUngrabPointer(x->dpy, CurrentTime);
    X.XUngrabKeyboard(x->dpy, CurrentTime);
    X.XFlush(x->dpy);
}

static char *shortcut_text(const nt_item *it) {
    if (!it->key) return NULL;
    char buf[160];
    snprintf(buf, sizeof(buf), "%s%s%s%s%s", (it->mods & NT_MOD_CTRL) ? "Ctrl+" : "",
             (it->mods & NT_MOD_SHIFT) ? "Shift+" : "", (it->mods & NT_MOD_ALT) ? "Alt+" : "",
             (it->mods & NT_MOD_SUPER) ? "Super+" : "", it->key);
    /* A single letter reads as on the keycap. */
    size_t n = strlen(buf);
    if (n && buf[n - 1] >= 'a' && buf[n - 1] <= 'z' && (n == 1 || buf[n - 2] == '+')) buf[n - 1] -= 32;
    return strdup(buf);
}

static uint8_t *row_icon(const nt_item *it, int size) {
    if (!it->png) return NULL;
    int w, h;
    uint8_t *rgba = nt_image_rgba(it->png, it->png_len, &w, &h);
    if (!rgba) return NULL;
    uint8_t *out = nt_image_resize(rgba, w, h, size, size);
    nt_image_free(rgba);
    return out;
}

/* Rows and sizes of [l] from the current state (its window untouched). */
static int level_measure(nt_xembed *x, xe_level *l) {
    const nt_state *s = x->state;
    int32_t first = l->parent ? (nt_item_of(s, l->parent) ? nt_item_of(s, l->parent)->first_child : 0)
                              : (s ? s->root_first : 0);
    int n = 0;
    for (int32_t id = first; id; id = nt_item_of(s, id)->next_sibling) n++;
    for (int i = 0; i < l->n; i++) {
        free(l->keys[i]);
        free(l->icons[i]);
    }
    free(l->ids); free(l->row_y); free(l->row_h); free(l->keys); free(l->icons);
    l->n = n;
    l->ids = calloc((size_t)n + 1, sizeof(int32_t));
    l->row_y = calloc((size_t)n + 1, sizeof(int));
    l->row_h = calloc((size_t)n + 1, sizeof(int));
    l->keys = calloc((size_t)n + 1, sizeof(char *));
    l->icons = calloc((size_t)n + 1, sizeof(uint8_t *));
    if (!l->ids || !l->row_y || !l->row_h || !l->keys || !l->icons) { l->n = 0; return 0; }

    int text_h = x->ascent + x->descent;
    int row = text_h + S(x, 8) > S(x, 24) ? text_h + S(x, 8) : S(x, 24);
    int has_check = 0, has_arrow = 0, label_w = 0, key_w = 0, y = S(x, 4) + 1;
    int i = 0;
    for (int32_t id = first; id; id = nt_item_of(s, id)->next_sibling, i++) {
        const nt_item *it = nt_item_of(s, id);
        l->ids[i] = id;
        l->row_y[i] = y;
        if (it->flags & NT_SEPARATOR) {
            l->row_h[i] = S(x, 9);
        } else {
            l->row_h[i] = row;
            int lw = text_width(x, it->text);
            if (lw > label_w) label_w = lw;
            l->keys[i] = shortcut_text(it);
            int kw = text_width(x, l->keys[i]);
            if (kw > key_w) key_w = kw;
            if (it->flags & NT_CHECKABLE) has_check = 1;
            else if ((l->icons[i] = row_icon(it, S(x, 16)))) has_check = 1;
            if (it->flags & NT_SUBMENU) has_arrow = 1;
        }
        y += l->row_h[i];
    }
    l->check_w = has_check ? S(x, 24) : 0;
    l->arrow_w = has_arrow ? S(x, 16) : 0;
    l->label_w = label_w;
    l->key_w = key_w;
    l->w = 2 + 2 * S(x, 10) + l->check_w + label_w + (key_w ? S(x, 28) + key_w : 0) + l->arrow_w;
    if (l->w < S(x, 120)) l->w = S(x, 120);
    if (l->w > x->sw) l->w = x->sw;
    l->h = y + S(x, 4) + 1;
    if (l->h > x->sh) l->h = x->sh;
    return 1;
}

static void put_rgba(nt_xembed *x, Drawable d, const uint8_t *rgba, int size, int px, int py, unsigned bg) {
    char *data = malloc((size_t)size * size * 4);
    if (!data) return;
    XImage *img = X.XCreateImage(x->dpy, x->visual, (unsigned)x->depth, ZPixmap, 0, data, (unsigned)size,
                                 (unsigned)size, 32, 0);
    if (!img) { free(data); return; }
    unsigned br = (bg >> 16) & 0xFF, bgc = (bg >> 8) & 0xFF, bb = bg & 0xFF;
    for (int j = 0; j < size; j++) {
        for (int i = 0; i < size; i++) {
            const uint8_t *p = rgba + ((size_t)j * size + i) * 4;
            unsigned a = p[3];
            unsigned r = (p[0] * a + br * (255 - a)) / 255;
            unsigned g = (p[1] * a + bgc * (255 - a)) / 255;
            unsigned b = (p[2] * a + bb * (255 - a)) / 255;
            XPutPixel(img, i, j, rgb(x, (r << 16) | (g << 8) | b));
        }
    }
    X.XPutImage(x->dpy, d, x->gc, img, 0, 0, px, py, (unsigned)size, (unsigned)size);
    XDestroyImage(img);
}

static void level_draw(nt_xembed *x, xe_level *l) {
    if (!l->win || l->w <= 0 || l->h <= 0) return;
    Display *d = x->dpy;
    GC gc = x->gc;
    Pixmap pm = X.XCreatePixmap(d, l->win, (unsigned)l->w, (unsigned)l->h, (unsigned)x->depth);
    X.XSetForeground(d, gc, rgb(x, C_BG));
    X.XFillRectangle(d, pm, gc, 0, 0, (unsigned)l->w, (unsigned)l->h);
    X.XSetForeground(d, gc, rgb(x, C_BORDER));
    X.XDrawRectangle(d, pm, gc, 0, 0, (unsigned)l->w - 1, (unsigned)l->h - 1);
    xft_draw *xd = x->font ? X.XftDrawCreate(d, pm, x->visual, x->cmap) : NULL;
    int pad = S(x, 10);
    for (int i = 0; i < l->n; i++) {
        const nt_item *it = nt_item_of(x->state, l->ids[i]);
        int ry = l->row_y[i], rh = l->row_h[i];
        if (!it || ry >= l->h) continue;
        if (it->flags & NT_SEPARATOR) {
            X.XSetForeground(d, gc, rgb(x, C_SEP));
            X.XFillRectangle(d, pm, gc, pad, ry + rh / 2, (unsigned)(l->w - 2 * pad), (unsigned)(S(x, 1)));
            continue;
        }
        int enabled = !(it->flags & NT_DISABLED);
        int selected = enabled && l->hover == i;
        unsigned bg = selected ? C_HL : C_BG;
        unsigned fg = !enabled ? C_DISABLED : selected ? C_HL_FG : C_FG;
        const xft_color *xc = !enabled ? &x->c_disabled : selected ? &x->c_hl_fg : &x->c_fg;
        if (selected) {
            X.XSetForeground(d, gc, rgb(x, bg));
            X.XFillRectangle(d, pm, gc, 1, ry, (unsigned)(l->w - 2), (unsigned)rh);
        }
        int cx = 1 + pad, cy = ry + rh / 2;
        if (it->flags & NT_CHECKABLE) {
            int b = S(x, 12);
            X.XSetForeground(d, gc, rgb(x, fg));
            X.XSetLineAttributes(d, gc, (unsigned)S(x, 1), LineSolid, CapButt, JoinMiter);
            X.XDrawRectangle(d, pm, gc, cx, cy - b / 2, (unsigned)b, (unsigned)b);
            if (it->flags & NT_CHECKED) {
                XPoint pts[3] = {{(short)(cx + S(x, 2)), (short)(cy)},
                                 {(short)(cx + S(x, 5)), (short)(cy + S(x, 3))},
                                 {(short)(cx + b - S(x, 2)), (short)(cy - S(x, 3))}};
                X.XSetLineAttributes(d, gc, (unsigned)S(x, 2), LineSolid, CapRound, JoinRound);
                X.XDrawLines(d, pm, gc, pts, 3, CoordModeOrigin);
            }
            X.XSetLineAttributes(d, gc, 0, LineSolid, CapButt, JoinMiter);
        } else if (l->icons[i]) {
            int sz = S(x, 16);
            put_rgba(x, pm, l->icons[i], sz, cx, cy - sz / 2, bg);
        }
        int baseline = ry + (rh - (x->ascent + x->descent)) / 2 + x->ascent;
        draw_text(x, pm, xd, gc, cx + l->check_w, baseline, it->text, fg, xc);
        if (l->keys[i]) {
            int kx = l->w - 1 - pad - l->arrow_w - text_width(x, l->keys[i]);
            draw_text(x, pm, xd, gc, kx, baseline, l->keys[i], selected ? C_HL_FG : C_DISABLED,
                      selected ? &x->c_hl_fg : &x->c_disabled);
        }
        if (it->flags & NT_SUBMENU) {
            int ax = l->w - 1 - pad - l->arrow_w / 2, a = S(x, 4);
            XPoint tri[3] = {{(short)(ax - a / 2), (short)(cy - a)}, {(short)(ax - a / 2), (short)(cy + a)},
                             {(short)(ax + a / 2 + 1), (short)cy}};
            X.XSetForeground(d, gc, rgb(x, fg));
            X.XFillPolygon(d, pm, gc, tri, 3, Convex, CoordModeOrigin);
        }
    }
    if (xd) X.XftDrawDestroy(xd);
    X.XCopyArea(d, pm, l->win, gc, 0, 0, (unsigned)l->w, (unsigned)l->h, 0, 0);
    X.XFreePixmap(d, pm);
}

static void clamp_on_screen(nt_xembed *x, int *px, int *py, int w, int h) {
    if (*px + w > x->sw) *px = x->sw - w;
    if (*py + h > x->sh) *py = x->sh - h;
    if (*px < 0) *px = 0;
    if (*py < 0) *py = 0;
}

/* Opens a level showing [parent]'s children. Level 0 opens at the pointer ([ax], [ay]); deeper
 * ones next to their row in the level above. */
static int level_open(nt_xembed *x, int32_t parent, int ax, int ay) {
    if (x->nlevels >= MAX_LEVELS) return 0;
    xe_level *l = &x->levels[x->nlevels];
    memset(l, 0, sizeof(*l));
    l->parent = parent;
    l->hover = -1;
    if (!level_measure(x, l) || l->n == 0) { level_free(x, l); return 0; }
    int px, py;
    if (x->nlevels == 0) {
        /* Below and right of the pointer; flipped up / left where the screen ends (a panel at the
         * bottom or on the right). */
        px = ax;
        py = ay;
        if (py + l->h > x->sh) py = ay - l->h;
        if (px + l->w > x->sw) px = ax - l->w;
    } else {
        xe_level *up = &x->levels[x->nlevels - 1];
        int row = 0;
        for (int i = 0; i < up->n; i++) if (up->ids[i] == parent) row = i;
        px = up->x + up->w - 1;
        if (px + l->w > x->sw) px = up->x - l->w + 1;
        py = up->y + up->row_y[row] - S(x, 4) - 1;
    }
    clamp_on_screen(x, &px, &py, l->w, l->h);
    l->x = px;
    l->y = py;
    long events = ExposureMask | ButtonPressMask | ButtonReleaseMask | PointerMotionMask | KeyPressMask;
    l->win = popup_window(x, px, py, l->w, l->h, MENU_NAME, x->a_type_menu, events);
    x->nlevels++;
    X.XMapRaised(x->dpy, l->win);
    return 1;
}

static int first_selectable(nt_xembed *x, xe_level *l, int from, int step) {
    for (int k = 0; k < l->n; k++) {
        int i = ((from + step * k) % l->n + l->n) % l->n;
        if (selectable(nt_item_of(x->state, l->ids[i]))) return i;
    }
    return -1;
}

static void grab(nt_xembed *x) {
    Window w = x->levels[0].win;
    unsigned mask = ButtonPressMask | ButtonReleaseMask | PointerMotionMask;
    /* The tray (or the click that opened us) may still hold a grab for a moment. */
    for (int i = 0; i < GRAB_ATTEMPTS; i++) {
        if (X.XGrabPointer(x->dpy, w, True, mask, GrabModeAsync, GrabModeAsync, None, None, CurrentTime) == GrabSuccess)
            break;
        usleep(10000);
    }
    for (int i = 0; i < GRAB_ATTEMPTS; i++) {
        if (X.XGrabKeyboard(x->dpy, w, True, GrabModeAsync, GrabModeAsync, CurrentTime) == GrabSuccess) break;
        usleep(10000);
    }
}

static void menu_open(nt_xembed *x, int px, int py) {
    if (x->nlevels || !x->state || !x->state->root_first) return;
    tip_hide(x);
    text_init(x);
    if (!level_open(x, 0, px, py)) return;
    level_draw(x, &x->levels[0]);
    grab(x);
    X.XFlush(x->dpy);
    if (x->ev.menu_opened) x->ev.menu_opened(x->ev.owner);
}

/* Opens the submenu of row [row] of level [li], closing deeper ones. With [select], its first
 * selectable entry is highlighted (keyboard). */
static void open_submenu(nt_xembed *x, int li, int row, int select) {
    xe_level *l = &x->levels[li];
    int32_t id = l->ids[row];
    if (x->nlevels > li + 1 && x->levels[li + 1].parent == id) {
        if (select && x->levels[li + 1].hover < 0) {
            x->levels[li + 1].hover = first_selectable(x, &x->levels[li + 1], 0, 1);
            level_draw(x, &x->levels[li + 1]);
        }
        return;
    }
    close_from(x, li + 1);
    if (!openable(nt_item_of(x->state, id))) return;
    if (!level_open(x, id, 0, 0)) return;
    xe_level *sub = &x->levels[x->nlevels - 1];
    if (select) sub->hover = first_selectable(x, sub, 0, 1);
    level_draw(x, sub);
}

static void activate(nt_xembed *x, int li, int row) {
    const nt_item *it = nt_item_of(x->state, x->levels[li].ids[row]);
    if (!selectable(it)) return;
    if (it->flags & NT_SUBMENU) {
        open_submenu(x, li, row, 1);
        return;
    }
    int32_t id = x->levels[li].ids[row];
    menu_close(x);
    if (x->ev.item_clicked) x->ev.item_clicked(x->ev.owner, id);
}

/* The level and row under root point ([rx], [ry]), deepest level first. Returns the level or -1;
 * *row is -1 over the padding. */
static int hit(nt_xembed *x, int rx, int ry, int *row) {
    *row = -1;
    for (int li = x->nlevels - 1; li >= 0; li--) {
        xe_level *l = &x->levels[li];
        if (rx < l->x || rx >= l->x + l->w || ry < l->y || ry >= l->y + l->h) continue;
        int ly = ry - l->y;
        for (int i = 0; i < l->n; i++) {
            if (ly >= l->row_y[i] && ly < l->row_y[i] + l->row_h[i]) *row = i;
        }
        return li;
    }
    return -1;
}

static void menu_motion(nt_xembed *x, int rx, int ry) {
    int row, li = hit(x, rx, ry, &row);
    if (li < 0 || row < 0) return;
    xe_level *l = &x->levels[li];
    if (l->hover != row) {
        l->hover = row;
        level_draw(x, l);
    }
    if (x->nlevels > li + 1 && x->levels[li + 1].parent != l->ids[row]) close_from(x, li + 1);
    if (openable(nt_item_of(x->state, l->ids[row]))) open_submenu(x, li, row, 0);
}

static void menu_key(nt_xembed *x, XKeyEvent *e) {
    KeySym sym = X.XLookupKeysym(e, 0);
    int li = x->nlevels - 1;
    xe_level *l = &x->levels[li];
    switch (sym) {
    case XK_Escape:
        if (li > 0) close_from(x, li);
        else menu_close(x);
        break;
    case XK_Left: case XK_KP_Left:
        if (li > 0) close_from(x, li);
        break;
    case XK_Up: case XK_KP_Up: case XK_Down: case XK_KP_Down: {
        int down = sym == XK_Down || sym == XK_KP_Down;
        int from = l->hover < 0 ? (down ? 0 : l->n - 1) : l->hover + (down ? 1 : -1);
        int next = first_selectable(x, l, from, down ? 1 : -1);
        if (next >= 0 && next != l->hover) {
            l->hover = next;
            level_draw(x, l);
        }
        break;
    }
    case XK_Right: case XK_KP_Right:
        if (l->hover >= 0 && openable(nt_item_of(x->state, l->ids[l->hover]))) open_submenu(x, li, l->hover, 1);
        break;
    case XK_Return: case XK_KP_Enter: case XK_space:
        if (l->hover >= 0) activate(x, li, l->hover);
        break;
    default:
        break;
    }
}

/* The menu under a new state: same structure → redrawn in place (an open menu stays open, as
 * with DBusMenu's ItemsPropertiesUpdated); a new structure → closed, its ids no longer mean the
 * same entries. A submenu that became disabled closes. */
static void menu_restate(nt_xembed *x, const nt_state *old, const nt_state *now) {
    if (!x->nlevels) return;
    int same = old && now && old->count == now->count && old->root_first == now->root_first;
    for (int i = 0; same && i < now->count; i++) {
        const nt_item *a = &old->items[i], *b = &now->items[i];
        uint32_t f = NT_SEPARATOR | NT_SUBMENU | NT_CHECKABLE;
        same = a->parent == b->parent && a->first_child == b->first_child && a->next_sibling == b->next_sibling &&
               (a->flags & f) == (b->flags & f);
    }
    if (!same) { menu_close(x); return; }
    for (int li = 1; li < x->nlevels; li++) {
        if (!openable(nt_item_of(now, x->levels[li].parent))) { close_from(x, li); break; }
    }
    for (int li = 0; li < x->nlevels; li++) {
        xe_level *l = &x->levels[li];
        level_measure(x, l);
        int px = l->x, py = l->y;
        clamp_on_screen(x, &px, &py, l->w, l->h);
        l->x = px;
        l->y = py;
        X.XMoveResizeWindow(x->dpy, l->win, px, py, (unsigned)l->w, (unsigned)l->h);
        level_draw(x, l);
    }
}

/* ========================================================================== */
/*  Icon                                                                      */
/* ========================================================================== */

static void icon_destroy(nt_xembed *x, int window_alive) {
    tip_hide(x);
    if (x->icon && window_alive) X.XDestroyWindow(x->dpy, x->icon);
    if (x->icon_gc) X.XFreeGC(x->dpy, x->icon_gc);
    if (x->icon_cmap) X.XFreeColormap(x->dpy, x->icon_cmap);
    x->icon = None;
    x->embedded = x->visible = 0;
    x->icon_gc = NULL;
    x->icon_cmap = None;
    x->pointer_in = 0;
    x->swallow_release = 0;
}

static VisualID tray_visual(nt_xembed *x) {
    Atom type;
    int format;
    unsigned long n, after;
    unsigned char *data = NULL;
    VisualID id = 0;
    if (X.XGetWindowProperty(x->dpy, x->manager, x->a_tray_visual, 0, 1, False, XA_VISUALID, &type, &format, &n,
                             &after, &data) == Success && data && format == 32 && n == 1)
        id = (VisualID)((unsigned long *)data)[0];
    if (data) X.XFree(data);
    return id;
}

static void icon_create(nt_xembed *x) {
    Visual *vis = x->visual;
    int depth = x->depth;
    x->argb = 0;
    for (int i = 0; i < 3; i++) x->icon_ch[i] = x->ch[i];
    VisualID vid = tray_visual(x);
    if (vid) {
        XVisualInfo tmpl;
        memset(&tmpl, 0, sizeof(tmpl));
        tmpl.visualid = vid;
        tmpl.screen = x->screen;
        int n = 0;
        XVisualInfo *vi = X.XGetVisualInfo(x->dpy, VisualIDMask | VisualScreenMask, &tmpl, &n);
        if (vi && n > 0 && vi->depth == 32 && vi->class == TrueColor) {
            vis = vi->visual;
            depth = 32;
            x->argb = 1;
            chan_init(&x->icon_ch[0], vi->red_mask);
            chan_init(&x->icon_ch[1], vi->green_mask);
            chan_init(&x->icon_ch[2], vi->blue_mask);
        }
        if (vi) X.XFree(vi);
    }
    XSetWindowAttributes a;
    memset(&a, 0, sizeof(a));
    unsigned long mask = CWEventMask;
    a.event_mask = ExposureMask | StructureNotifyMask | ButtonPressMask | ButtonReleaseMask | EnterWindowMask |
                   LeaveWindowMask;
    if (x->argb) {
        x->icon_cmap = X.XCreateColormap(x->dpy, x->root, vis, AllocNone);
        a.colormap = x->icon_cmap;
        a.background_pixel = 0;
        a.border_pixel = 0;
        mask |= CWColormap | CWBackPixel | CWBorderPixel;
    } else {
        a.background_pixmap = ParentRelative;
        mask |= CWBackPixmap;
    }
    x->iw = x->ih = 22;
    x->icon_visual = vis;
    x->icon = X.XCreateWindow(x->dpy, x->root, 0, 0, (unsigned)x->iw, (unsigned)x->ih, 0, depth, InputOutput, vis,
                              mask, &a);
    x->icon_gc = X.XCreateGC(x->dpy, x->icon, 0, NULL);
    long info[2] = {0, XEMBED_MAPPED};
    X.XChangeProperty(x->dpy, x->icon, x->a_xembed_info, x->a_xembed_info, 32, PropModeReplace,
                      (unsigned char *)info, 2);
    set_common_props(x, x->icon);
    set_text(x, x->icon, tooltip_text(x));
    x->scaled_size = 0; /* repaint from scratch in the new window */
}

/* Docks into the tray that owns the selection now, if any; otherwise waits for its MANAGER. */
static void try_dock(nt_xembed *x) {
    if (x->icon || x->broken) return;
    Window owner = X.XGetSelectionOwner(x->dpy, x->a_sel);
    if (owner == None) return;
    x->manager = owner;
    X.XSelectInput(x->dpy, owner, StructureNotifyMask);
    icon_create(x);
    XEvent ev;
    memset(&ev, 0, sizeof(ev));
    ev.xclient.type = ClientMessage;
    ev.xclient.window = owner;
    ev.xclient.message_type = x->a_opcode;
    ev.xclient.format = 32;
    ev.xclient.data.l[0] = CurrentTime;
    ev.xclient.data.l[1] = SYSTEM_TRAY_REQUEST_DOCK;
    ev.xclient.data.l[2] = (long)x->icon;
    X.XSendEvent(x->dpy, owner, False, NoEventMask, &ev);
    X.XFlush(x->dpy);
}

/* The icon left its tray (destroyed with it, or handed back to the root): dock again only into a
 * tray that is not the one we just lost; that one comes back with a MANAGER message. */
static void icon_lost(nt_xembed *x, int window_alive) {
    Window lost = x->manager;
    icon_destroy(x, window_alive);
    x->manager = None;
    Window owner = X.XGetSelectionOwner(x->dpy, x->a_sel);
    if (owner != None && owner != lost) try_dock(x);
}

static void ensure_scaled(nt_xembed *x, int size) {
    const nt_state *s = x->state;
    uint64_t h = (s && s->icon_src) ? fnv(s->icon_src, s->icon_src_len) : 0;
    if (x->scaled && x->scaled_size == size && x->scaled_hash == h) return;
    free(x->scaled);
    x->scaled = NULL;
    x->scaled_size = size;
    x->scaled_hash = h;
    if (!h) return;
    int w, hh;
    uint8_t *rgba = nt_image_rgba(s->icon_src, s->icon_src_len, &w, &hh);
    if (!rgba) return;
    x->scaled = nt_image_resize(rgba, w, hh, size, size);
    nt_image_free(rgba);
}

static void paint_icon(nt_xembed *x) {
    if (!x->icon || x->iw <= 0 || x->ih <= 0) return;
    int w = x->iw, h = x->ih, size = w < h ? w : h;
    if (size > 512) size = 512;
    ensure_scaled(x, size);
    int ox = (w - size) / 2, oy = (h - size) / 2;
    if (x->argb) {
        char *data = calloc((size_t)w * h, 4);
        if (!data) return;
        XImage *img = X.XCreateImage(x->dpy, x->icon_visual, 32, ZPixmap, 0, data, (unsigned)w, (unsigned)h, 32, 0);
        if (!img) { free(data); return; }
        for (int j = 0; x->scaled && j < size; j++) {
            for (int i = 0; i < size; i++) {
                const uint8_t *p = x->scaled + ((size_t)j * size + i) * 4;
                unsigned a = p[3];
                unsigned long px = ((unsigned long)a << 24) | chan_pack(&x->icon_ch[0], p[0] * a / 255) |
                                   chan_pack(&x->icon_ch[1], p[1] * a / 255) | chan_pack(&x->icon_ch[2], p[2] * a / 255);
                XPutPixel(img, ox + i, oy + j, px);
            }
        }
        X.XPutImage(x->dpy, x->icon, x->icon_gc, img, 0, 0, 0, 0, (unsigned)w, (unsigned)h);
        XDestroyImage(img);
        return;
    }
    /* Opaque window: the tray's background (ParentRelative) read back and the icon blended in. */
    X.XClearWindow(x->dpy, x->icon);
    if (!x->scaled) return;
    XImage *img = X.XGetImage(x->dpy, x->icon, 0, 0, (unsigned)w, (unsigned)h, AllPlanes, ZPixmap);
    if (!img) return;
    for (int j = 0; j < size; j++) {
        for (int i = 0; i < size; i++) {
            const uint8_t *p = x->scaled + ((size_t)j * size + i) * 4;
            unsigned a = p[3];
            if (!a) continue;
            unsigned long bg = XGetPixel(img, ox + i, oy + j);
            unsigned long out = 0;
            for (int c = 0; c < 3; c++) {
                unsigned b = chan_unpack(&x->icon_ch[c], bg);
                out |= chan_pack(&x->icon_ch[c], (p[c] * a + b * (255 - a)) / 255);
            }
            XPutPixel(img, ox + i, oy + j, out);
        }
    }
    X.XPutImage(x->dpy, x->icon, x->icon_gc, img, 0, 0, 0, 0, (unsigned)w, (unsigned)h);
    XDestroyImage(img);
}

/* ========================================================================== */
/*  Events                                                                    */
/* ========================================================================== */

static xe_level *level_of(nt_xembed *x, Window w) {
    for (int i = 0; i < x->nlevels; i++) if (x->levels[i].win == w) return &x->levels[i];
    return NULL;
}

static void on_press(nt_xembed *x, XButtonEvent *e) {
    if (x->nlevels) {
        int row;
        if (hit(x, e->x_root, e->y_root, &row) < 0) {
            /* Outside the menu: it closes, and that click opens nothing (on the icon, its release
             * would reopen it). */
            menu_close(x);
            x->swallow_release = e->window == x->icon;
        }
        return;
    }
    if (e->window == x->icon) tip_hide(x);
}

static void on_release(nt_xembed *x, XButtonEvent *e) {
    if (x->nlevels) {
        int row, li = hit(x, e->x_root, e->y_root, &row);
        if (li >= 0 && row >= 0) activate(x, li, row);
        return;
    }
    if (e->window != x->icon) return;
    if (x->swallow_release) { x->swallow_release = 0; return; }
    if (e->x < 0 || e->y < 0 || e->x >= x->iw || e->y >= x->ih) return; /* dragged off the icon */
    tip_hide(x);
    if (e->button == Button1) {
        if (x->state && x->state->click) {
            if (x->ev.primary) x->ev.primary(x->ev.owner, e->x_root, e->y_root);
        } else {
            menu_open(x, e->x_root, e->y_root);
        }
    } else if (e->button == Button3) {
        menu_open(x, e->x_root, e->y_root);
    }
}

static void handle(nt_xembed *x, XEvent *e) {
    switch (e->type) {
    case ClientMessage:
        /* A tray started (or took the selection over): dock into it. */
        if (e->xclient.message_type == x->a_manager && (Atom)e->xclient.data.l[1] == x->a_sel) {
            if (x->icon) icon_destroy(x, 1);
            x->manager = None;
            try_dock(x);
        }
        break;
    case DestroyNotify:
        if (e->xdestroywindow.window == x->icon) icon_lost(x, 0);
        else if (e->xdestroywindow.window == x->manager) x->manager = None;
        break;
    case ReparentNotify:
        if (e->xreparent.window == x->icon) {
            if (e->xreparent.parent == x->root) icon_lost(x, 1);
            else x->embedded = 1;
        }
        break;
    case UnmapNotify:
        if (e->xunmap.window == x->icon) x->visible = 0;
        break;
    case ConfigureNotify:
        if (e->xconfigure.window == x->icon && (e->xconfigure.width != x->iw || e->xconfigure.height != x->ih)) {
            x->iw = e->xconfigure.width;
            x->ih = e->xconfigure.height;
            paint_icon(x);
        }
        break;
    case Expose:
        if (e->xexpose.count) break;
        if (e->xexpose.window == x->icon) paint_icon(x);
        else if (e->xexpose.window == x->tip) tip_draw(x);
        else if (level_of(x, e->xexpose.window)) level_draw(x, level_of(x, e->xexpose.window));
        break;
    case ButtonPress:
        on_press(x, &e->xbutton);
        break;
    case ButtonRelease:
        on_release(x, &e->xbutton);
        break;
    case MotionNotify:
        if (x->nlevels) menu_motion(x, e->xmotion.x_root, e->xmotion.y_root);
        break;
    case KeyPress:
        if (x->nlevels) menu_key(x, &e->xkey);
        break;
    case EnterNotify:
        if (e->xcrossing.window == x->icon) {
            x->pointer_in = 1;
            if (!x->nlevels && !x->tip) x->tip_at = mono_ms() + TOOLTIP_DELAY_MS;
        }
        break;
    case LeaveNotify:
        if (e->xcrossing.window == x->icon) {
            x->pointer_in = 0;
            tip_hide(x);
        }
        break;
    default:
        break;
    }
}

/* ========================================================================== */
/*  API                                                                       */
/* ========================================================================== */

nt_xembed *nt_xembed_open(const nt_xembed_events *events, const char *name) {
    pthread_once(&g_x_once, load_x);
    if (!X.ok) return NULL;
    const char *display = getenv("DISPLAY");
    if (!display || !*display) return NULL;
    Display *dpy = X.XOpenDisplay(NULL);
    if (!dpy) return NULL;
    nt_xembed *x = calloc(1, sizeof(nt_xembed));
    if (!x) { X.XCloseDisplay(dpy); return NULL; }
    for (int code = 1; code < 256; code++) X.XESetWireToError(dpy, code, drop_error);
    if (X.XSetIOErrorExitHandler) X.XSetIOErrorExitHandler(dpy, io_exit, x);

    x->ev = *events;
    x->dpy = dpy;
    x->scale = 1;
    x->screen = DefaultScreen(dpy);
    x->root = RootWindow(dpy, x->screen);
    x->visual = DefaultVisual(dpy, x->screen);
    x->depth = DefaultDepth(dpy, x->screen);
    x->cmap = DefaultColormap(dpy, x->screen);
    x->sw = DisplayWidth(dpy, x->screen);
    x->sh = DisplayHeight(dpy, x->screen);
    chan_init(&x->ch[0], x->visual->red_mask);
    chan_init(&x->ch[1], x->visual->green_mask);
    chan_init(&x->ch[2], x->visual->blue_mask);

    const char *n = (name && *name) ? name : "nucleus-tray";
    size_t len = strlen(n);
    x->wm_class = malloc(2 * len + 2);
    if (x->wm_class) {
        memcpy(x->wm_class, n, len + 1);
        memcpy(x->wm_class + len + 1, n, len + 1);
        x->wm_class_len = (int)(2 * len + 2);
    }

    char sel[40];
    snprintf(sel, sizeof(sel), "_NET_SYSTEM_TRAY_S%d", x->screen);
    x->a_sel = X.XInternAtom(dpy, sel, False);
    x->a_opcode = X.XInternAtom(dpy, "_NET_SYSTEM_TRAY_OPCODE", False);
    x->a_manager = X.XInternAtom(dpy, "MANAGER", False);
    x->a_xembed_info = X.XInternAtom(dpy, "_XEMBED_INFO", False);
    x->a_tray_visual = X.XInternAtom(dpy, "_NET_SYSTEM_TRAY_VISUAL", False);
    x->a_pid = X.XInternAtom(dpy, "_NET_WM_PID", False);
    x->a_net_name = X.XInternAtom(dpy, "_NET_WM_NAME", False);
    x->a_utf8 = X.XInternAtom(dpy, "UTF8_STRING", False);
    x->a_type = X.XInternAtom(dpy, "_NET_WM_WINDOW_TYPE", False);
    x->a_type_menu = X.XInternAtom(dpy, "_NET_WM_WINDOW_TYPE_POPUP_MENU", False);
    x->a_type_tooltip = X.XInternAtom(dpy, "_NET_WM_WINDOW_TYPE_TOOLTIP", False);

    /* MANAGER is sent to the root window with StructureNotifyMask. */
    X.XSelectInput(dpy, x->root, StructureNotifyMask);
    x->gc = X.XCreateGC(dpy, x->root, 0, NULL);
    X.XFlush(dpy);
    return x;
}

void nt_xembed_close(nt_xembed *x) {
    if (!x) return;
    if (!x->broken) {
        menu_close(x);
        icon_destroy(x, 1);
        if (x->gc) X.XFreeGC(x->dpy, x->gc);
        if (x->font) X.XftFontClose(x->dpy, x->font);
        if (x->fontset) X.XFreeFontSet(x->dpy, x->fontset);
        if (x->colors_ready) {
            X.XftColorFree(x->dpy, x->visual, x->cmap, &x->c_fg);
            X.XftColorFree(x->dpy, x->visual, x->cmap, &x->c_hl_fg);
            X.XftColorFree(x->dpy, x->visual, x->cmap, &x->c_disabled);
            X.XftColorFree(x->dpy, x->visual, x->cmap, &x->c_tip_fg);
        }
        /* Closing the connection destroys whatever is left; the tray drops the icon. */
        X.XCloseDisplay(x->dpy);
    } else {
        /* A broken connection is never touched again (closing it would fail once more). */
        for (int i = 0; i < x->nlevels; i++) x->levels[i].win = None;
        close_from(x, 0);
    }
    free(x->scaled);
    free(x->wm_class);
    free(x);
}

void nt_xembed_show(nt_xembed *x, const nt_state *old, const nt_state *now) {
    if (x->broken) return;
    x->state = now;
    int tip_changed = !old || strcmp(old->tooltip ? old->tooltip : "", now->tooltip ? now->tooltip : "") != 0;
    menu_restate(x, old, now);
    if (!x->icon) {
        try_dock(x);
    } else {
        if (tip_changed) {
            set_text(x, x->icon, tooltip_text(x));
            if (x->tip) tip_show(x);
        }
        paint_icon(x); /* a no-op scale when the icon did not change, then one blit */
    }
    X.XFlush(x->dpy);
}

int nt_xembed_fd(nt_xembed *x) {
    return x->broken ? -1 : ConnectionNumber(x->dpy);
}

void nt_xembed_dispatch(nt_xembed *x) {
    while (!x->broken && X.XPending(x->dpy) > 0) {
        XEvent e;
        X.XNextEvent(x->dpy, &e);
        handle(x, &e);
    }
    if (x->broken) return;
    if (x->tip_at && mono_ms() >= x->tip_at) {
        x->tip_at = 0;
        if (x->pointer_in && !x->nlevels) tip_show(x);
    }
    X.XFlush(x->dpy);
}

int nt_xembed_timeout_ms(nt_xembed *x) {
    if (x->broken) return -1;
    if (X.XEventsQueued(x->dpy, QueuedAlready) > 0) return 0;
    if (!x->tip_at) return -1;
    int64_t left = x->tip_at - mono_ms();
    return left <= 0 ? 0 : (int)left;
}

/* A dock request alone is not an embedded icon. Also notice selection
 * changes without MANAGER and a panel hiding the icon's ancestor. */
void nt_xembed_check(nt_xembed *x) {
    if (x->broken) return;
    Window owner = X.XGetSelectionOwner(x->dpy, x->a_sel);
    if (x->broken) return;
    if (owner != x->manager) {
        icon_destroy(x, 1);
        x->manager = None;
    }
    if (!x->icon) {
        if (owner != None) try_dock(x);
        return;
    }
    XWindowAttributes attrs;
    x->visible = x->embedded && X.XGetWindowAttributes(x->dpy, x->icon, &attrs) &&
                 attrs.map_state == IsViewable;
}

int nt_xembed_available(nt_xembed *x) {
    return !x->broken && x->manager && x->icon && x->embedded && x->visible;
}

int nt_xembed_broken(nt_xembed *x) {
    return x->broken;
}
