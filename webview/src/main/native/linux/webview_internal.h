/*
 * WebKitGTK backend of the webview module: shared declarations.
 *
 * Rules (docs/internals/webview.md, "Linux"): handles are registry ids; GTK and WebKit are only
 * touched on the GTK thread (Tao's event loop), other threads post their work there; requests
 * carry an id and are answered exactly once; strings cross JNI as UTF-16.
 */
#ifndef NUCLEUS_WEBVIEW_INTERNAL_H
#define NUCLEUS_WEBVIEW_INTERNAL_H

#include <jni.h>
#include <stdint.h>

#include <gtk/gtk.h>
#include <webkit2/webkit2.h>

typedef struct NucleusWebView NucleusWebView;

struct NucleusWebView {
    jlong handle;
    /* GTK thread only. NULL once torn down. */
    WebKitWebView *web_view;
    WebKitUserContentManager *content;
    struct NucleusContext *context;

    /* Navigation bookkeeping (GTK thread). */
    guint load_generation;
    guint pending_timeout;
    gboolean failed_current; /* load-failed already counted the navigation FINISHED closes */

    /* Pending permission requests (GTK thread): jlong* request_id -> WebKitPermissionRequest* (+1 ref). */
    GHashTable *pending_permissions;
    jlong next_permission_id;

    /* State the GTK thread caches for the getters of any thread (under the view's lock). */
    GMutex lock;
    gchar *cached_url;
    gchar *cached_title;
    gboolean cached_loading;
    gboolean pending_load;
    gboolean cached_can_go_back;
    gboolean cached_can_go_forward;
    gint64 completed_navigations;

    gint ref_count; /* atomic: registry + work in flight */
};

/* webview_view.c */
NucleusWebView *webview_lookup(jlong handle);     /* +1, or NULL; webview_unref() it */
void webview_unref(NucleusWebView *view);
gboolean webview_on_gtk_thread(void);
/* Runs [work] on the GTK thread with the view, or [gone] (may be NULL) when it no longer exists. */
typedef void (*WebviewWork)(NucleusWebView *view, gpointer data);
typedef void (*WebviewGone)(jlong handle, gpointer data);
void webview_with_view(jlong handle, WebviewWork work, WebviewGone gone, gpointer data, GDestroyNotify free_data);
void webview_start_navigation(NucleusWebView *view, void (*load)(WebKitWebView *web_view, gpointer data), gpointer data);
void webview_stop_navigation(NucleusWebView *view);
void webview_refresh_cache(NucleusWebView *view);

/* webview_jni.c: JNI environment, strings and callbacks into WebKitLinuxBridge. */
JNIEnv *webview_env(void);
/* UTF-16 to UTF-8; unpaired surrogates become U+FFFD, or `\uXXXX` with [escape_lone] (scripts). */
gchar *webview_utf8(JNIEnv *env, jstring s, gboolean escape_lone);
jstring webview_jstring(JNIEnv *env, const gchar *utf8);
void webview_json_append(GString *out, const gchar *utf8);
#define WEBVIEW_PERMISSION_CAMERA (1 << 0)
#define WEBVIEW_PERMISSION_MICROPHONE (1 << 1)
#define WEBVIEW_PERMISSION_DISPLAY_CAPTURE (1 << 2)

gboolean webview_call_navigate(jlong handle, const gchar *url);
void webview_call_ipc(jlong handle, const gchar *json);
void webview_call_js_result(jlong handle, jlong request_id, const gchar *json);
void webview_call_cookies(jlong handle, jlong request_id, const gchar *json);
void webview_call_screenshot(jlong handle, jlong request_id, const guint8 *png, gsize length);
void webview_call_load_error(jlong handle, gint64 navigation, gint code, const gchar *description);
gboolean webview_call_permission_request(jlong handle, jlong request_id, const gchar *origin, jint resources);

#endif /* NUCLEUS_WEBVIEW_INTERNAL_H */
