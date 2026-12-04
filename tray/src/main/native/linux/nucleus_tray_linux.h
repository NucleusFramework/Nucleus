/*
 * nucleus_tray_linux.h – what the two halves of the Linux tray share: the immutable state a tray
 * shows (built by nativeSubmit, applied by the tray's own thread), and the image helpers.
 *
 *   nucleus_tray_linux.c   StatusNotifierItem + DBusMenu over sd-bus, the loop, the JNI bridge
 *   nucleus_tray_xembed.c  the XEmbed system tray fallback, used while no SNI host is there
 */

#ifndef NUCLEUS_TRAY_LINUX_H
#define NUCLEUS_TRAY_LINUX_H

#include <jni.h>
#include <stddef.h>
#include <stdint.h>

#define NT_HIDDEN __attribute__((visibility("hidden")))

/* Menu entry flags (LinuxNativeBridge.FLAG_*). */
#define NT_DISABLED  1u
#define NT_CHECKED   2u
#define NT_SEPARATOR 4u
#define NT_CHECKABLE 8u
#define NT_SUBMENU   16u

/* Shortcut modifiers (LinuxNativeBridge.MOD_*). */
#define NT_MOD_CTRL  1u
#define NT_MOD_SHIFT 2u
#define NT_MOD_ALT   4u
#define NT_MOD_SUPER 8u

typedef struct {
    int      width;
    int      height;
    uint8_t *argb;     /* ARGB32, network byte order */
    size_t   len;
} nt_pixmap;

typedef struct {
    nt_pixmap *levels;
    int        count;
} nt_icon;

/* One menu entry. Its DBusMenu id is its pre-order index + 1 (the root is 0), so an unchanged
 * menu keeps its ids and a host's cache stays valid across submits. */
typedef struct {
    char     *label;         /* DBusMenu label, encoded so the host shows it literally (escape_label) */
    char     *text;          /* the label as given, for menus we draw ourselves (XEmbed) */
    uint32_t  flags;
    int       depth;
    int32_t   parent;        /* id of the parent entry, 0 for top level */
    int32_t   first_child;   /* id, 0 = none */
    int32_t   next_sibling;  /* id, 0 = none */
    uint8_t  *png;           /* icon-data (PNG only) */
    size_t    png_len;
    char     *key;           /* shortcut key name, NULL = no shortcut */
    uint32_t  mods;
    jobject   callback;      /* Runnable, global ref, may be NULL */
} nt_item;

typedef struct {
    int       keep_icon;     /* the icon did not load: keep showing the current one */
    uint8_t  *icon_src;      /* the icon file's bytes, to tell a new icon from the same one */
    size_t    icon_src_len;
    nt_icon   icon;
    char     *tooltip;
    jobject   click;         /* ClickCallback, global ref, NULL = no primary action */
    jobject   menu_opened;   /* Runnable, global ref, may be NULL */
    int       count;
    nt_item  *items;         /* items[i] has id i + 1 */
    int32_t   root_first;    /* id of the first top-level entry, 0 = empty menu */
} nt_state;

static inline const nt_item *nt_item_of(const nt_state *s, int32_t id) {
    return (s && id >= 1 && id <= s->count) ? &s->items[id - 1] : NULL;
}

/* Decodes PNG / JPEG bytes to straight RGBA (w x h). NULL when they do not decode. */
NT_HIDDEN uint8_t *nt_image_rgba(const uint8_t *bytes, size_t len, int *w, int *h);
/* A copy of RGBA [src] resized to dw x dh (straight alpha). NULL on failure. Free with free(). */
NT_HIDDEN uint8_t *nt_image_resize(const uint8_t *src, int w, int h, int dw, int dh);
NT_HIDDEN void nt_image_free(uint8_t *rgba);

#endif /* NUCLEUS_TRAY_LINUX_H */
