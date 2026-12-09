#include "webview_internal.h"

#include <string.h>
#include "../jni/nucleus_webview_jni.h"

/* ── Registry ─────────────────────────────────────────────────────────── */

/*
 * Handles are ids, never pointers: a call on a released view finds nothing. The imported handle
 * was the state's address, freed on release while calls were still on their way.
 */
static GMutex g_views_lock;
static GHashTable *g_views = NULL; /* jlong* -> NucleusWebView* (one reference) */
static jlong g_next_handle = 1;
static GThread *g_gtk_thread = NULL;

static void view_free(NucleusWebView *view) {
    g_mutex_lock(&view->lock);
    g_clear_pointer(&view->cached_url, g_free);
    g_clear_pointer(&view->cached_title, g_free);
    g_mutex_unlock(&view->lock);
    g_mutex_clear(&view->lock);
    g_free(view);
}

void webview_unref(NucleusWebView *view) {
    if (view != NULL && g_atomic_int_dec_and_test(&view->ref_count)) view_free(view);
}

NucleusWebView *webview_lookup(jlong handle) {
    if (handle == 0) return NULL;
    g_mutex_lock(&g_views_lock);
    NucleusWebView *view = g_views != NULL ? g_hash_table_lookup(g_views, &handle) : NULL;
    if (view != NULL) g_atomic_int_inc(&view->ref_count);
    g_mutex_unlock(&g_views_lock);
    return view;
}

static NucleusWebView *webview_unregister(jlong handle) {
    g_mutex_lock(&g_views_lock);
    NucleusWebView *view = NULL;
    if (g_views != NULL) {
        view = g_hash_table_lookup(g_views, &handle);
        if (view != NULL) g_hash_table_steal(g_views, &handle); /* the registry's reference moves to the caller */
    }
    g_mutex_unlock(&g_views_lock);
    return view;
}

/* ── GTK thread ───────────────────────────────────────────────────────── */

/* The thread that created the first view: composition, i.e. Tao's event loop, GTK's thread. */
gboolean webview_on_gtk_thread(void) {
    return g_gtk_thread != NULL && g_thread_self() == g_gtk_thread;
}

typedef struct {
    jlong handle;
    WebviewWork work;
    WebviewGone gone;
    gpointer data;
    GDestroyNotify free_data;
} Posted;

static void run_posted(Posted *p) {
    NucleusWebView *view = webview_lookup(p->handle);
    if (view != NULL && view->web_view != NULL) {
        p->work(view, p->data);
    } else if (p->gone != NULL) {
        p->gone(p->handle, p->data);
    }
    webview_unref(view);
}

static gboolean posted_source(gpointer data) {
    run_posted(data);
    return G_SOURCE_REMOVE;
}

static void posted_free(gpointer data) {
    Posted *p = data;
    if (p->free_data != NULL && p->data != NULL) p->free_data(p->data);
    g_free(p);
}

/*
 * Off the GTK thread, work goes to GTK's own loop in order. An idle source attached to the
 * default context is only ever dispatched by the loop that iterates it: g_main_context_invoke
 * would run the work on the calling thread whenever that thread can acquire the context.
 */
static void post_to_gtk(GSourceFunc fn, gpointer data, GDestroyNotify destroy) {
    GSource *source = g_idle_source_new();
    g_source_set_priority(source, G_PRIORITY_DEFAULT);
    g_source_set_callback(source, fn, data, destroy);
    g_source_attach(source, g_main_context_default());
    g_source_unref(source);
}

void webview_with_view(jlong handle, WebviewWork work, WebviewGone gone, gpointer data, GDestroyNotify free_data) {
    Posted *p = g_new0(Posted, 1);
    p->handle = handle;
    p->work = work;
    p->gone = gone;
    p->data = data;
    p->free_data = free_data;
    if (webview_on_gtk_thread()) {
        run_posted(p);
        posted_free(p);
    } else if (g_gtk_thread == NULL) {
        // No view was ever made: nothing to run on.
        if (gone != NULL) gone(handle, data);
        posted_free(p);
    } else {
        post_to_gtk(posted_source, p, posted_free);
    }
}

/* ── Data contexts ────────────────────────────────────────────────────── */

/*
 * One WebKitWebContext per data directory, shared by its views: one network process and one
 * cookie jar per directory, as a browser profile. The imported backend made a context per view,
 * and an ephemeral one when no directory was given: cookies were never shared, never kept.
 */
struct NucleusContext {
    gchar *key;
    WebKitWebContext *context;
    gint views;
};

static GHashTable *g_contexts = NULL; /* key -> NucleusContext*, GTK thread */

static struct NucleusContext *context_acquire(const gchar *data_dir, const gchar *cache_dir, gboolean incognito) {
    if (g_contexts == NULL) g_contexts = g_hash_table_new(g_str_hash, g_str_equal);
    gchar *key = incognito ? g_strdup("\001incognito") : g_strdup(data_dir != NULL ? data_dir : "\001default");
    struct NucleusContext *ctx = g_hash_table_lookup(g_contexts, key);
    if (ctx != NULL) {
        g_free(key);
        ctx->views++;
        return ctx;
    }
    WebKitWebsiteDataManager *manager;
    if (incognito) {
        manager = webkit_website_data_manager_new_ephemeral();
    } else if (data_dir != NULL) {
        gchar *cache = cache_dir != NULL ? g_strdup(cache_dir) : g_build_filename(data_dir, "cache", NULL);
        manager = webkit_website_data_manager_new("base-data-directory", data_dir, "base-cache-directory", cache, NULL);
        g_free(cache);
    } else {
        manager = webkit_website_data_manager_new(NULL, NULL);
    }
    ctx = g_new0(struct NucleusContext, 1);
    ctx->key = key;
    ctx->context = webkit_web_context_new_with_website_data_manager(manager);
    if (!incognito && data_dir != NULL) {
        // Without a storage file the jar lives in memory only, whatever the data directory.
        gchar *path = g_build_filename(data_dir, "cookies.sqlite", NULL);
        webkit_cookie_manager_set_persistent_storage(
            webkit_website_data_manager_get_cookie_manager(manager), path, WEBKIT_COOKIE_PERSISTENT_STORAGE_SQLITE);
        g_free(path);
    }
    g_object_unref(manager);
    ctx->views = 1;
    g_hash_table_insert(g_contexts, ctx->key, ctx);
    return ctx;
}

/* The context goes with its last view; its views keep their own reference until finalized. */
static void context_release(struct NucleusContext *ctx) {
    if (ctx == NULL || --ctx->views > 0) return;
    g_hash_table_remove(g_contexts, ctx->key);
    g_object_unref(ctx->context);
    g_free(ctx->key);
    g_free(ctx);
}

/* ── Cached state ─────────────────────────────────────────────────────── */

/* GTK thread. The getters of any thread read this, never WebKit. */
void webview_refresh_cache(NucleusWebView *view) {
    WebKitWebView *wv = view->web_view;
    if (wv == NULL) return;
    gchar *url = g_strdup(webkit_web_view_get_uri(wv));
    gchar *title = g_strdup(webkit_web_view_get_title(wv));
    gboolean loading = webkit_web_view_is_loading(wv);
    gboolean back = webkit_web_view_can_go_back(wv);
    gboolean forward = webkit_web_view_can_go_forward(wv);
    g_mutex_lock(&view->lock);
    g_free(view->cached_url);
    view->cached_url = url;
    g_free(view->cached_title);
    view->cached_title = title;
    view->cached_loading = loading;
    view->cached_can_go_back = back;
    view->cached_can_go_forward = forward;
    g_mutex_unlock(&view->lock);
}

static void set_pending(NucleusWebView *view, gboolean pending) {
    g_mutex_lock(&view->lock);
    view->pending_load = pending;
    g_mutex_unlock(&view->lock);
}

/* ── Navigation bookkeeping ───────────────────────────────────────────── */

/* A navigation WebKit never reports on (a same-document one) must not leave loading set. */
#define PENDING_LOAD_TIMEOUT_MS 10000

static void settle(NucleusWebView *view) {
    if (view->pending_timeout != 0) {
        g_source_remove(view->pending_timeout);
        view->pending_timeout = 0;
    }
    webview_refresh_cache(view);
    set_pending(view, FALSE);
}

typedef struct {
    jlong handle;
    guint generation;
} Expiry;

static gboolean expire_pending(gpointer data) {
    Expiry *e = data;
    NucleusWebView *view = webview_lookup(e->handle);
    if (view != NULL && view->web_view != NULL && view->load_generation == e->generation) {
        view->pending_timeout = 0;
        settle(view);
    }
    webview_unref(view);
    return G_SOURCE_REMOVE;
}

/*
 * WebKit turns `is-loading` on when the provisional load starts, which comes after the call
 * that asked for it, while the new URL is published from inside that call: a poll in between
 * saw "not loading, has a URL" and declared a page that did not exist yet Finished. A
 * navigation started here is loading from the call on, until WebKit reports it.
 */
void webview_start_navigation(NucleusWebView *view, void (*load)(WebKitWebView *web_view, gpointer data), gpointer data) {
    if (view->web_view == NULL) return;
    set_pending(view, TRUE);
    guint generation = ++view->load_generation;
    if (view->pending_timeout != 0) {
        g_source_remove(view->pending_timeout);
        view->pending_timeout = 0;
    }
    load(view->web_view, data);
    if (generation != view->load_generation || view->web_view == NULL) return; // replaced or released meanwhile
    Expiry *e = g_new0(Expiry, 1);
    e->handle = view->handle;
    e->generation = generation;
    view->pending_timeout = g_timeout_add_full(G_PRIORITY_DEFAULT, PENDING_LOAD_TIMEOUT_MS, expire_pending, e, g_free);
}

void webview_stop_navigation(NucleusWebView *view) {
    view->load_generation++;
    if (view->web_view != NULL) webkit_web_view_stop_loading(view->web_view);
    settle(view);
}

/* ── Signals ──────────────────────────────────────────────────────────── */

static gboolean on_decide_policy(WebKitWebView *wv, WebKitPolicyDecision *decision, WebKitPolicyDecisionType type,
                                 NucleusWebView *view) {
    if (type != WEBKIT_POLICY_DECISION_TYPE_NAVIGATION_ACTION && type != WEBKIT_POLICY_DECISION_TYPE_NEW_WINDOW_ACTION) {
        return FALSE;
    }
    WebKitNavigationAction *action =
        webkit_navigation_policy_decision_get_navigation_action(WEBKIT_NAVIGATION_POLICY_DECISION(decision));
    const gchar *uri = webkit_uri_request_get_uri(webkit_navigation_action_get_request(action));
    // Documents made in memory are never offered to listeners.
    if (uri == NULL || g_str_has_prefix(uri, "about:") || g_str_has_prefix(uri, "data:") ||
        g_str_has_prefix(uri, "blob:")) {
        return FALSE;
    }
    // A listener may release this view; both stay alive until the decision is made.
    g_object_ref(decision);
    g_object_ref(wv);
    g_atomic_int_inc(&view->ref_count);
    gchar *url = g_strdup(uri);
    guint generation = view->load_generation;
    gboolean allow = webview_call_navigate(view->handle, url);
    g_free(url);
    if (allow && view->web_view == wv) {
        webkit_policy_decision_use(decision);
    } else {
        // Refused (or released meanwhile): a navigation we started is over, unless a listener
        // started another one in its place.
        if (view->web_view == wv && generation == view->load_generation) settle(view);
        webkit_policy_decision_ignore(decision);
    }
    webview_unref(view);
    g_object_unref(wv);
    g_object_unref(decision);
    return TRUE;
}

static gchar *extract_origin(const gchar *uri_str) {
    if (uri_str == NULL || uri_str[0] == '\0') return g_strdup("");
    GUri *uri = g_uri_parse(uri_str, G_URI_FLAGS_NONE, NULL);
    if (uri == NULL) return g_strdup(uri_str);
    const gchar *scheme = g_uri_get_scheme(uri);
    const gchar *host = g_uri_get_host(uri);
    gint port = g_uri_get_port(uri);
    gchar *origin;
    if (scheme != NULL && host != NULL && host[0] != '\0') {
        gboolean ipv6 = strchr(host, ':') != NULL;
        if (port > 0) {
            origin = g_strdup_printf(ipv6 ? "%s://[%s]:%d" : "%s://%s:%d", scheme, host, port);
        } else {
            origin = g_strdup_printf(ipv6 ? "%s://[%s]" : "%s://%s", scheme, host);
        }
    } else {
        origin = g_strdup(uri_str);
    }
    g_uri_unref(uri);
    return origin;
}

/*
 * Media permission requests (camera, microphone, display capture; Nucleus#1001). The request is
 * stored under an id before calling into Kotlin so a handler can answer it either synchronously
 * inside the callback or asynchronously later from any thread. Unhandled requests return FALSE
 * (WebKitGTK denies them); unanswered requests left at teardown are denied and released there.
 */
static gboolean on_permission_request(WebKitWebView *wv, WebKitPermissionRequest *request, NucleusWebView *view) {
    if (view->web_view == NULL || !WEBKIT_IS_USER_MEDIA_PERMISSION_REQUEST(request)) {
        return FALSE;
    }
    WebKitUserMediaPermissionRequest *media = WEBKIT_USER_MEDIA_PERMISSION_REQUEST(request);
    jint resources = 0;
    if (webkit_user_media_permission_is_for_display_device(media)) {
        resources |= WEBVIEW_PERMISSION_DISPLAY_CAPTURE;
    } else if (webkit_user_media_permission_is_for_video_device(media)) {
        resources |= WEBVIEW_PERMISSION_CAMERA;
    }
    if (webkit_user_media_permission_is_for_audio_device(media)) {
        resources |= WEBVIEW_PERMISSION_MICROPHONE;
    }
    if (resources == 0) return FALSE;

    if (view->pending_permissions == NULL) {
        view->pending_permissions = g_hash_table_new_full(g_int64_hash, g_int64_equal, g_free, NULL);
    }
    jlong request_id = ++view->next_permission_id;
    jlong *key = g_new(jlong, 1);
    *key = request_id;
    g_hash_table_insert(view->pending_permissions, key, g_object_ref(request));

    // A handler may release this view synchronously; keep everything alive across the callback.
    g_object_ref(request);
    g_object_ref(wv);
    g_atomic_int_inc(&view->ref_count);

    gchar *origin = extract_origin(webkit_web_view_get_uri(wv));
    gboolean handled = webview_call_permission_request(view->handle, request_id, origin, resources);
    g_free(origin);

    gboolean result = TRUE;
    if (!handled && view->pending_permissions != NULL) {
        WebKitPermissionRequest *pending = g_hash_table_lookup(view->pending_permissions, &request_id);
        if (pending != NULL) {
            g_hash_table_remove(view->pending_permissions, &request_id);
            g_object_unref(pending);
            result = FALSE;
        }
    }
    webview_unref(view);
    g_object_unref(wv);
    g_object_unref(request);
    return result;
}

static void on_load_changed(WebKitWebView *wv, WebKitLoadEvent event, NucleusWebView *view) {
    (void)wv;
    switch (event) {
        case WEBKIT_LOAD_STARTED:
            view->failed_current = FALSE;
            settle(view);
            break;
        case WEBKIT_LOAD_FINISHED:
            // load-failed already counted a navigation that failed: FINISHED follows it.
            if (!view->failed_current) {
                g_mutex_lock(&view->lock);
                view->completed_navigations++;
                g_mutex_unlock(&view->lock);
            }
            view->failed_current = FALSE;
            settle(view);
            break;
        default:
            webview_refresh_cache(view);
            break;
    }
}

/*
 * A main-frame load that failed, for errorsForCurrentRequest (ComposeNativeWebview#69). Counted
 * here rather than at the FINISHED that follows: the error is tagged with the count of the
 * navigation it ends, and a poll between the two would have dropped it. A load cancelled by the
 * one replacing it, or refused by a navigation listener, is no error.
 */
static gboolean on_load_failed(WebKitWebView *wv, WebKitLoadEvent event, gchar *uri, GError *error,
                               NucleusWebView *view) {
    (void)wv;
    (void)event;
    (void)uri;
    g_mutex_lock(&view->lock);
    gint64 navigation = ++view->completed_navigations;
    g_mutex_unlock(&view->lock);
    view->failed_current = TRUE;
    gboolean ignored = error == NULL ||
        g_error_matches(error, WEBKIT_NETWORK_ERROR, WEBKIT_NETWORK_ERROR_CANCELLED) ||
        g_error_matches(error, WEBKIT_POLICY_ERROR, WEBKIT_POLICY_ERROR_FRAME_LOAD_INTERRUPTED_BY_POLICY_CHANGE);
    if (!ignored) webview_call_load_error(view->handle, navigation, error->code, error->message);
    settle(view);
    // Handled: WebKitGTK's default handler loads an error page of its own, a navigation that
    // moved the count past the one the error belongs to. The previous page stays, as on macOS.
    return TRUE;
}

static void on_notify(GObject *object, GParamSpec *pspec, NucleusWebView *view) {
    (void)object;
    (void)pspec;
    webview_refresh_cache(view);
}

static void on_history_changed(WebKitBackForwardList *list, WebKitBackForwardListItem *added, gpointer removed,
                               NucleusWebView *view) {
    (void)list;
    (void)added;
    (void)removed;
    webview_refresh_cache(view);
}

static void on_process_terminated(WebKitWebView *wv, WebKitWebProcessTerminationReason reason, NucleusWebView *view) {
    (void)wv;
    (void)reason;
    settle(view);
}

/*
 * What the page passed to window.ipc.postMessage, as JSON (JSON.stringify of a string escapes
 * lone surrogates and U+0000; jsc_value_to_string loses the first and stops at the second),
 * decoded on the Kotlin side.
 */
static void on_script_message(WebKitUserContentManager *manager, WebKitJavascriptResult *result,
                              NucleusWebView *view) {
    (void)manager;
    if (result == NULL || view->web_view == NULL) return;
    JSCValue *value = webkit_javascript_result_get_js_value(result);
    if (value == NULL) return;
    gchar *json = jsc_value_to_json(value, 0);
    if (json != NULL) webview_call_ipc(view->handle, json);
    g_free(json);
}

/*
 * Undo / redo keys. WebKitGTK takes its key bindings from GtkTextView, which has none for undo
 * in GTK 3: browsers bind Ctrl+Z themselves, as an application action. This runs after WebKit:
 * WebKit dispatches a key to the page first and sends it back through GTK only when the page
 * left it alone, so a page that handles Ctrl+Z itself (preventDefault) keeps it.
 */
static gboolean on_key_unhandled(GtkWidget *widget, GdkEventKey *event, NucleusWebView *view) {
    (void)widget;
    if (view->web_view == NULL) return FALSE;
    GdkModifierType mods = event->state & (GDK_CONTROL_MASK | GDK_SHIFT_MASK | GDK_MOD1_MASK | GDK_SUPER_MASK);
    guint key = gdk_keyval_to_lower(event->keyval);
    const gchar *command = NULL;
    if (mods == GDK_CONTROL_MASK && key == GDK_KEY_z) {
        command = WEBKIT_EDITING_COMMAND_UNDO;
    } else if ((mods == (GDK_CONTROL_MASK | GDK_SHIFT_MASK) && key == GDK_KEY_z) ||
               (mods == GDK_CONTROL_MASK && key == GDK_KEY_y)) {
        command = WEBKIT_EDITING_COMMAND_REDO;
    }
    if (command == NULL) return FALSE;
    webkit_web_view_execute_editing_command(view->web_view, command);
    return TRUE;
}

/*
 * The view's background under WebKit. WebKit paints nothing until its first frame, nor in the
 * strip a resize uncovers before the web process re-renders at the new size, and the Compose
 * surface leaves a transparent hole over the view: the desktop showed through the window there
 * (and the popup's theme background on X11). Runs before WebKit's own draw, which covers it.
 * Its colour is its own copy, freed with the widget: the widget is still drawn after teardown,
 * until NativeView removes it.
 */
static gboolean on_draw_background(GtkWidget *widget, cairo_t *cr, GdkRGBA *background) {
    (void)widget;
    if (background->alpha <= 0.0) return FALSE;
    cairo_save(cr);
    cairo_set_operator(cr, CAIRO_OPERATOR_SOURCE);
    gdk_cairo_set_source_rgba(cr, background);
    cairo_paint(cr);
    cairo_restore(cr);
    return FALSE;
}

static void free_background(gpointer data, GClosure *closure) {
    (void)closure;
    gdk_rgba_free(data);
}

static void teardown(NucleusWebView *view);

/* The toplevel went first (window closed): GTK destroys its children, WebKit included. */
static void on_destroy(GtkWidget *widget, NucleusWebView *view) {
    (void)widget;
    teardown(view);
}

/* ── Creation / release ───────────────────────────────────────────────── */

/* `window.ipc.postMessage`, the transport of the JS bridge on every desktop backend. */
static const char *IPC_SHIM =
    "if (typeof window.ipc === 'undefined') {"
    "  window.ipc = {"
    "    postMessage: function (message) {"
    "      window.webkit.messageHandlers.ipc.postMessage("
    "        typeof message === 'string' ? message : JSON.stringify(message));"
    "    }"
    "  };"
    "}";

static void add_script(WebKitUserContentManager *content, const gchar *source, WebKitUserContentInjectedFrames frames) {
    if (source == NULL || source[0] == '\0') return;
    WebKitUserScript *script =
        webkit_user_script_new(source, frames, WEBKIT_USER_SCRIPT_INJECT_AT_DOCUMENT_START, NULL, NULL);
    webkit_user_content_manager_add_script(content, script);
    webkit_user_script_unref(script);
}

#define BRIDGE(name) Java_dev_nucleusframework_webview_web_linux_WebKitLinuxBridge_##name

/* GTK thread (composition). Returns 0 when no view can be made. */
JNIEXPORT jlong JNICALL BRIDGE(nativeCreate)(JNIEnv *env, jclass clazz, jstring user_agent, jstring data_directory,
                                            jstring cache_directory, jstring init_script, jstring js_bridge_script,
                                            jboolean incognito, jboolean enable_devtools, jboolean javascript_enabled,
                                            jdouble zoom_level, jint background_argb) {
    (void)clazz;
    if (g_gtk_thread == NULL) {
        g_gtk_thread = g_thread_self();
    } else if (!webview_on_gtk_thread()) {
        return 0;
    }

    gchar *data_dir = webview_utf8(env, data_directory, FALSE);
    gchar *cache_dir = webview_utf8(env, cache_directory, FALSE);
    struct NucleusContext *ctx = context_acquire(data_dir, cache_dir, incognito);
    g_free(data_dir);
    g_free(cache_dir);

    WebKitUserContentManager *content = webkit_user_content_manager_new();
    add_script(content, IPC_SHIM, WEBKIT_USER_CONTENT_INJECT_ALL_FRAMES);
    gchar *bridge = webview_utf8(env, js_bridge_script, TRUE);
    add_script(content, bridge, WEBKIT_USER_CONTENT_INJECT_ALL_FRAMES);
    g_free(bridge);
    gchar *init = webview_utf8(env, init_script, TRUE);
    add_script(content, init, WEBKIT_USER_CONTENT_INJECT_TOP_FRAME);
    g_free(init);

    WebKitSettings *settings = webkit_settings_new();
    webkit_settings_set_enable_javascript(settings, javascript_enabled ? TRUE : FALSE);
    webkit_settings_set_enable_developer_extras(settings, enable_devtools ? TRUE : FALSE);
    webkit_settings_set_javascript_can_access_clipboard(settings, TRUE);
    webkit_settings_set_enable_write_console_messages_to_stdout(settings, FALSE);
    webkit_settings_set_enable_media_stream(settings, TRUE);
    if (g_object_class_find_property(G_OBJECT_GET_CLASS(settings), "enable-webrtc") != NULL) {
        g_object_set(settings, "enable-webrtc", TRUE, NULL);
    }
    gchar *ua = webview_utf8(env, user_agent, FALSE);
    if (ua != NULL && ua[0] != '\0') webkit_settings_set_user_agent(settings, ua);
    g_free(ua);

    WebKitWebView *wv = WEBKIT_WEB_VIEW(g_object_new(WEBKIT_TYPE_WEB_VIEW, "web-context", ctx->context,
                                                     "user-content-manager", content, "settings", settings, NULL));
    g_object_unref(settings);
    if (wv == NULL) {
        g_object_unref(content);
        context_release(ctx);
        return 0;
    }
    // Ours until teardown; NativeView gets a reference of its own (nativeRetainWidget).
    g_object_ref_sink(wv);
    if (zoom_level > 0.0) webkit_web_view_set_zoom_level(wv, zoom_level);

    // No stylesheet forcing the page white any more: the view's own background shows under a
    // page that has none, and a page's own background shows as it is.
    guint32 c = (guint32)background_argb;
    GdkRGBA background = {((c >> 16) & 0xFF) / 255.0, ((c >> 8) & 0xFF) / 255.0, (c & 0xFF) / 255.0,
                          ((c >> 24) & 0xFF) / 255.0};
    webkit_web_view_set_background_color(wv, &background);

    NucleusWebView *view = g_new0(NucleusWebView, 1);
    g_mutex_init(&view->lock);
    view->ref_count = 1; /* the registry's */
    view->web_view = wv;
    view->content = content;
    view->context = ctx;

    g_mutex_lock(&g_views_lock);
    if (g_views == NULL) g_views = g_hash_table_new_full(g_int64_hash, g_int64_equal, g_free, NULL);
    view->handle = g_next_handle++;
    jlong *key = g_new(jlong, 1);
    *key = view->handle;
    g_hash_table_insert(g_views, key, view);
    g_mutex_unlock(&g_views_lock);

    // Connected before the handler is registered, so the first postMessage is not missed.
    g_signal_connect(content, "script-message-received::ipc", G_CALLBACK(on_script_message), view);
    webkit_user_content_manager_register_script_message_handler(content, "ipc");
    g_signal_connect(wv, "decide-policy", G_CALLBACK(on_decide_policy), view);
    g_signal_connect(wv, "permission-request", G_CALLBACK(on_permission_request), view);
    g_signal_connect(wv, "load-changed", G_CALLBACK(on_load_changed), view);
    g_signal_connect(wv, "load-failed", G_CALLBACK(on_load_failed), view);
    g_signal_connect(wv, "notify::uri", G_CALLBACK(on_notify), view);
    g_signal_connect(wv, "notify::title", G_CALLBACK(on_notify), view);
    g_signal_connect(wv, "notify::is-loading", G_CALLBACK(on_notify), view);
    g_signal_connect(wv, "web-process-terminated", G_CALLBACK(on_process_terminated), view);
    g_signal_connect(wv, "destroy", G_CALLBACK(on_destroy), view);
    g_signal_connect_data(wv, "draw", G_CALLBACK(on_draw_background), gdk_rgba_copy(&background), free_background, 0);
    g_signal_connect_after(wv, "key-press-event", G_CALLBACK(on_key_unhandled), view);
    g_signal_connect(webkit_web_view_get_back_forward_list(wv), "changed", G_CALLBACK(on_history_changed), view);
    webview_refresh_cache(view);
    return view->handle;
}

/*
 * GTK thread. Detaches every handler and lets go of WebKit; the widget itself goes with its last
 * reference, the one NativeView drops once it has removed it from the window. Removing it here
 * would pull it out from under the host, which still places it until then.
 */
static void teardown(NucleusWebView *view) {
    WebKitWebView *wv = view->web_view;
    if (wv == NULL) return;
    view->web_view = NULL;
    view->load_generation++;
    if (view->pending_timeout != 0) {
        g_source_remove(view->pending_timeout);
        view->pending_timeout = 0;
    }
    g_mutex_lock(&view->lock);
    view->pending_load = FALSE;
    view->cached_loading = FALSE;
    g_mutex_unlock(&view->lock);
    g_signal_handlers_disconnect_by_data(webkit_web_view_get_back_forward_list(wv), view);
    g_signal_handlers_disconnect_by_data(wv, view);
    if (view->pending_permissions != NULL) {
        GHashTable *pending = view->pending_permissions;
        view->pending_permissions = NULL;
        GHashTableIter iter;
        gpointer key, value;
        g_hash_table_iter_init(&iter, pending);
        while (g_hash_table_iter_next(&iter, &key, &value)) {
            WebKitPermissionRequest *req = value;
            webkit_permission_request_deny(req);
            g_object_unref(req);
        }
        g_hash_table_destroy(pending);
    }
    if (view->content != NULL) {
        g_signal_handlers_disconnect_by_data(view->content, view);
        webkit_user_content_manager_unregister_script_message_handler(view->content, "ipc");
        webkit_user_content_manager_remove_all_scripts(view->content);
        g_clear_object(&view->content);
    }
    if (!gtk_widget_in_destruction(GTK_WIDGET(wv))) webkit_web_view_stop_loading(wv);
    context_release(view->context);
    view->context = NULL;
    g_object_unref(wv);
}

static gboolean teardown_source(gpointer data) {
    teardown(data);
    return G_SOURCE_REMOVE;
}

static void teardown_done(gpointer data) {
    webview_unref(data);
}

/* Any thread. Calls on [handle] find nothing from here on; WebKit is let go on the GTK thread. */
JNIEXPORT void JNICALL BRIDGE(nativeRelease)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    NucleusWebView *view = webview_unregister(handle); /* carries the registry's reference */
    if (view == NULL) return;
    if (webview_on_gtk_thread()) {
        teardown(view);
        webview_unref(view);
    } else {
        post_to_gtk(teardown_source, view, teardown_done);
    }
}

/*
 * GTK thread. The widget with a reference of its own, for NativeView: NativeView takes none, and
 * removing the widget from its container dropped the last one, under the host.
 */
JNIEXPORT jlong JNICALL BRIDGE(nativeRetainWidget)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    if (!webview_on_gtk_thread()) return 0;
    NucleusWebView *view = webview_lookup(handle);
    jlong widget = 0;
    if (view != NULL && view->web_view != NULL) widget = (jlong)(uintptr_t)g_object_ref(view->web_view);
    webview_unref(view);
    return widget;
}

static gboolean unref_source(gpointer data) {
    g_object_unref(data);
    return G_SOURCE_REMOVE;
}

/* Any thread: drops the reference nativeRetainWidget handed out, on the GTK thread. */
JNIEXPORT void JNICALL BRIDGE(nativeReleaseWidget)(JNIEnv *env, jclass clazz, jlong widget) {
    (void)env;
    (void)clazz;
    if (widget == 0) return;
    if (webview_on_gtk_thread()) {
        g_object_unref((gpointer)(uintptr_t)widget);
    } else {
        post_to_gtk(unref_source, (gpointer)(uintptr_t)widget, NULL);
    }
}

typedef struct {
    jlong request_id;
    gboolean granted;
} PermissionReply;

static void respond_permission_work(NucleusWebView *view, gpointer data) {
    PermissionReply *reply = data;
    if (view->pending_permissions == NULL) return;
    WebKitPermissionRequest *req = g_hash_table_lookup(view->pending_permissions, &reply->request_id);
    if (req == NULL) return;
    g_hash_table_remove(view->pending_permissions, &reply->request_id);
    if (reply->granted) {
        webkit_permission_request_allow(req);
    } else {
        webkit_permission_request_deny(req);
    }
    g_object_unref(req);
}

/* Any thread: answers a pending WebKitPermissionRequest on the GTK thread. */
JNIEXPORT void JNICALL BRIDGE(nativeRespondPermissionRequest)(JNIEnv *env, jclass clazz, jlong handle, jlong request_id,
                                                              jboolean granted) {
    (void)env;
    (void)clazz;
    PermissionReply *reply = g_new0(PermissionReply, 1);
    reply->request_id = request_id;
    reply->granted = granted ? TRUE : FALSE;
    webview_with_view(handle, respond_permission_work, NULL, reply, g_free);
}
