/*
 * nucleus_tray_xembed.h – the XEmbed system tray fallback of the Linux tray (#988).
 *
 * Used by a tray while no StatusNotifierItem host is on the session bus (Trinity, GNOME without
 * the AppIndicator extension on X11, stalonetray / trayer / old panels): the icon docks into the
 * X11 system tray (System Tray Protocol Specification, _NET_SYSTEM_TRAY_S<n>) and the menu is a
 * popup drawn here. libX11 (and libXft when present) are dlopen'd: nothing links against X11.
 *
 * Everything runs on the tray's own thread, like the sd-bus side: one X connection per tray,
 * polled by the tray loop. The state is the tray's current nt_state, read only between show()
 * calls (the caller frees the previous one after show() returns).
 */

#ifndef NUCLEUS_TRAY_XEMBED_H
#define NUCLEUS_TRAY_XEMBED_H

#include "nucleus_tray_linux.h"

typedef struct nt_xembed nt_xembed;

/* What the user did, reported on the tray thread (owner is the tray). */
typedef struct {
    void *owner;
    void (*primary)(void *owner, int x, int y);       /* left click with a primary action */
    void (*item_clicked)(void *owner, int32_t id);    /* a menu entry, the menu already closed */
    void (*menu_opened)(void *owner);
} nt_xembed_events;

/* Opens an X connection and starts watching for a system tray. NULL without a display or libX11.
 * [name] goes to WM_CLASS. The icon docks on the first show(). */
NT_HIDDEN nt_xembed *nt_xembed_open(const nt_xembed_events *events, const char *name);
/* Removes the icon (the tray drops it), closes the menu and the connection. */
NT_HIDDEN void nt_xembed_close(nt_xembed *x);
/* [now] is the state to show; [old] the one shown so far (NULL at first), still valid here. */
NT_HIDDEN void nt_xembed_show(nt_xembed *x, const nt_state *old, const nt_state *now);
/* The connection's fd to poll for input, -1 once broken. */
NT_HIDDEN int nt_xembed_fd(nt_xembed *x);
/* Handles every queued event and due timer, then flushes. */
NT_HIDDEN void nt_xembed_dispatch(nt_xembed *x);
/* Milliseconds until the next timer, -1 for none. */
NT_HIDDEN int nt_xembed_timeout_ms(nt_xembed *x);
/* Refresh the selection owner and the mapped state of an embedded icon. */
NT_HIDDEN void nt_xembed_check(nt_xembed *x);
/* The most recent check found a viewable, embedded icon. */
NT_HIDDEN int nt_xembed_available(nt_xembed *x);
/* True once the X connection is gone: close it, nothing more will show. */
NT_HIDDEN int nt_xembed_broken(nt_xembed *x);

#endif /* NUCLEUS_TRAY_XEMBED_H */
