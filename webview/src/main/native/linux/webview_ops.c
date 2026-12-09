#include "webview_internal.h"

#include <libsoup/soup.h>
#include <jsc/jsc.h>
#include <cairo.h>
#include <string.h>
#include "../jni/nucleus_webview_jni.h"

#define BRIDGE(name) Java_dev_nucleusframework_webview_web_linux_WebKitLinuxBridge_##name

/* ── State (any thread: cached on the GTK thread) ─────────────────────── */

JNIEXPORT jboolean JNICALL BRIDGE(nativeIsLoading)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    NucleusWebView *view = webview_lookup(handle);
    if (view == NULL) return JNI_FALSE;
    g_mutex_lock(&view->lock);
    gboolean loading = view->pending_load || view->cached_loading;
    g_mutex_unlock(&view->lock);
    webview_unref(view);
    return loading ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL BRIDGE(nativeCompletedNavigations)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    NucleusWebView *view = webview_lookup(handle);
    if (view == NULL) return -1;
    g_mutex_lock(&view->lock);
    jlong count = view->completed_navigations;
    g_mutex_unlock(&view->lock);
    webview_unref(view);
    return count;
}

static jstring cached_string(JNIEnv *env, jlong handle, gboolean title) {
    NucleusWebView *view = webview_lookup(handle);
    if (view == NULL) return NULL;
    g_mutex_lock(&view->lock);
    gchar *s = g_strdup(title ? view->cached_title : view->cached_url);
    g_mutex_unlock(&view->lock);
    webview_unref(view);
    jstring out = (s != NULL && s[0] != '\0') ? webview_jstring(env, s) : NULL;
    g_free(s);
    return out;
}

JNIEXPORT jstring JNICALL BRIDGE(nativeCurrentUrl)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    return cached_string(env, handle, FALSE);
}

JNIEXPORT jstring JNICALL BRIDGE(nativeGetTitle)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    return cached_string(env, handle, TRUE);
}

static jboolean cached_history(jlong handle, gboolean forward) {
    NucleusWebView *view = webview_lookup(handle);
    if (view == NULL) return JNI_FALSE;
    g_mutex_lock(&view->lock);
    gboolean can = forward ? view->cached_can_go_forward : view->cached_can_go_back;
    g_mutex_unlock(&view->lock);
    webview_unref(view);
    return can ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL BRIDGE(nativeCanGoBack)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    return cached_history(handle, FALSE);
}

JNIEXPORT jboolean JNICALL BRIDGE(nativeCanGoForward)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    return cached_history(handle, TRUE);
}

/* ── Navigation ───────────────────────────────────────────────────────── */

typedef struct {
    gchar *url;
    gchar *html;
    GPtrArray *headers; /* name, value, name, value… */
} LoadData;

static void load_data_free(gpointer data) {
    LoadData *d = data;
    g_free(d->url);
    g_free(d->html);
    if (d->headers != NULL) g_ptr_array_unref(d->headers);
    g_free(d);
}

static void load_request(WebKitWebView *wv, gpointer data) {
    LoadData *d = data;
    WebKitURIRequest *request = webkit_uri_request_new(d->url);
    SoupMessageHeaders *headers = webkit_uri_request_get_http_headers(request);
    if (headers != NULL && d->headers != NULL) {
        for (guint i = 0; i + 1 < d->headers->len; i += 2) {
            soup_message_headers_replace(headers, g_ptr_array_index(d->headers, i), g_ptr_array_index(d->headers, i + 1));
        }
    }
    webkit_web_view_load_request(wv, request);
    g_object_unref(request);
}

static void load_html(WebKitWebView *wv, gpointer data) {
    LoadData *d = data;
    webkit_web_view_load_html(wv, d->html, d->url);
}

static void start_load(NucleusWebView *view, gpointer data) {
    LoadData *d = data;
    webview_start_navigation(view, d->html != NULL ? load_html : load_request, d);
}

JNIEXPORT void JNICALL BRIDGE(nativeLoadUrl)(JNIEnv *env, jclass clazz, jlong handle, jstring url,
                                            jobjectArray header_names, jobjectArray header_values) {
    (void)clazz;
    LoadData *d = g_new0(LoadData, 1);
    d->url = webview_utf8(env, url, FALSE);
    if (d->url == NULL || d->url[0] == '\0') {
        load_data_free(d);
        return;
    }
    if (header_names != NULL && header_values != NULL) {
        d->headers = g_ptr_array_new_with_free_func(g_free);
        jsize count = MIN((*env)->GetArrayLength(env, header_names), (*env)->GetArrayLength(env, header_values));
        for (jsize i = 0; i < count; i++) {
            jstring jn = (jstring)(*env)->GetObjectArrayElement(env, header_names, i);
            jstring jv = (jstring)(*env)->GetObjectArrayElement(env, header_values, i);
            gchar *n = webview_utf8(env, jn, FALSE);
            gchar *v = webview_utf8(env, jv, FALSE);
            if (n != NULL && n[0] != '\0' && v != NULL) {
                g_ptr_array_add(d->headers, n);
                g_ptr_array_add(d->headers, v);
            } else {
                g_free(n);
                g_free(v);
            }
            if (jn != NULL) (*env)->DeleteLocalRef(env, jn);
            if (jv != NULL) (*env)->DeleteLocalRef(env, jv);
        }
    }
    webview_with_view(handle, start_load, NULL, d, load_data_free);
}

/* Unpaired surrogates become U+FFFD: UTF-8 cannot carry them, and a browser decodes them so. */
JNIEXPORT void JNICALL BRIDGE(nativeLoadHtml)(JNIEnv *env, jclass clazz, jlong handle, jstring html, jstring base_url) {
    (void)clazz;
    LoadData *d = g_new0(LoadData, 1);
    d->html = webview_utf8(env, html, FALSE);
    d->url = webview_utf8(env, base_url, FALSE);
    if (d->html == NULL) {
        load_data_free(d);
        return;
    }
    webview_with_view(handle, start_load, NULL, d, load_data_free);
}

static void go_back(WebKitWebView *wv, gpointer data) {
    (void)data;
    webkit_web_view_go_back(wv);
}

static void go_forward(WebKitWebView *wv, gpointer data) {
    (void)data;
    webkit_web_view_go_forward(wv);
}

static void do_reload(WebKitWebView *wv, gpointer data) {
    (void)data;
    webkit_web_view_reload(wv);
}

static void work_back(NucleusWebView *view, gpointer data) {
    (void)data;
    if (webkit_web_view_can_go_back(view->web_view)) webview_start_navigation(view, go_back, NULL);
}

static void work_forward(NucleusWebView *view, gpointer data) {
    (void)data;
    if (webkit_web_view_can_go_forward(view->web_view)) webview_start_navigation(view, go_forward, NULL);
}

static void work_reload(NucleusWebView *view, gpointer data) {
    (void)data;
    webview_start_navigation(view, do_reload, NULL);
}

static void work_stop(NucleusWebView *view, gpointer data) {
    (void)data;
    webview_stop_navigation(view);
}

JNIEXPORT void JNICALL BRIDGE(nativeGoBack)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    webview_with_view(handle, work_back, NULL, NULL, NULL);
}

JNIEXPORT void JNICALL BRIDGE(nativeGoForward)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    webview_with_view(handle, work_forward, NULL, NULL, NULL);
}

JNIEXPORT void JNICALL BRIDGE(nativeReload)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    webview_with_view(handle, work_reload, NULL, NULL, NULL);
}

JNIEXPORT void JNICALL BRIDGE(nativeStopLoading)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    webview_with_view(handle, work_stop, NULL, NULL, NULL);
}

static void work_zoom(NucleusWebView *view, gpointer data) {
    webkit_web_view_set_zoom_level(view->web_view, *(gdouble *)data);
}

JNIEXPORT void JNICALL BRIDGE(nativeSetZoomLevel)(JNIEnv *env, jclass clazz, jlong handle, jdouble zoom) {
    (void)env;
    (void)clazz;
    if (!(zoom > 0.0)) return;
    gdouble *z = g_new(gdouble, 1);
    *z = zoom;
    webview_with_view(handle, work_zoom, NULL, z, g_free);
}

static void work_focus(NucleusWebView *view, gpointer data) {
    (void)data;
    gtk_widget_grab_focus(GTK_WIDGET(view->web_view));
}

JNIEXPORT void JNICALL BRIDGE(nativeFocus)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    webview_with_view(handle, work_focus, NULL, NULL, NULL);
}

static void work_devtools(NucleusWebView *view, gpointer data) {
    WebKitWebInspector *inspector = webkit_web_view_get_inspector(view->web_view);
    if (GPOINTER_TO_INT(data)) {
        // The inspector needs developer extras, whatever the settings said at creation.
        webkit_settings_set_enable_developer_extras(webkit_web_view_get_settings(view->web_view), TRUE);
        if (inspector != NULL) webkit_web_inspector_show(inspector);
    } else if (inspector != NULL) {
        webkit_web_inspector_close(inspector);
    }
}

JNIEXPORT void JNICALL BRIDGE(nativeOpenDevTools)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    webview_with_view(handle, work_devtools, NULL, GINT_TO_POINTER(1), NULL);
}

JNIEXPORT void JNICALL BRIDGE(nativeCloseDevTools)(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    webview_with_view(handle, work_devtools, NULL, GINT_TO_POINTER(0), NULL);
}

/* ── Requests ─────────────────────────────────────────────────────────── */

/* Every request carries its id both ways: answers used to be paired with callers by arrival order. */
typedef struct {
    jlong handle;
    jlong request_id;
    gchar *text;
    gint remaining;
    /* setCookie */
    gchar *name, *value, *domain, *path, *same_site;
    gboolean secure, http_only;
    jlong expires_ms;
    gboolean all;
} Request;

static Request *request_new(jlong handle, jlong request_id) {
    Request *r = g_new0(Request, 1);
    r->handle = handle;
    r->request_id = request_id;
    return r;
}

static void request_free(gpointer data) {
    Request *r = data;
    g_free(r->text);
    g_free(r->name);
    g_free(r->value);
    g_free(r->domain);
    g_free(r->path);
    g_free(r->same_site);
    g_free(r);
}

/* ── Scripts ──────────────────────────────────────────────────────────── */

/*
 * The result as JSON, the form WebView2 answers with: JSON.stringify in JavaScriptCore, which
 * escapes U+0000 and lone surrogates, so the UTF-8 that carries it loses nothing. undefined,
 * a value JSON cannot hold, and a script that throws answer null.
 */
static void on_script_done(GObject *source, GAsyncResult *result, gpointer data) {
    Request *r = data;
    GError *error = NULL;
    JSCValue *value = webkit_web_view_evaluate_javascript_finish(WEBKIT_WEB_VIEW(source), result, &error);
    if (error != NULL) {
        gboolean script = error->domain == WEBKIT_JAVASCRIPT_ERROR;
        webview_call_js_result(r->handle, r->request_id, script ? "null" : NULL);
        g_error_free(error);
    } else {
        gchar *json = value != NULL ? jsc_value_to_json(value, 0) : NULL;
        webview_call_js_result(r->handle, r->request_id, json != NULL ? json : "null");
        g_free(json);
    }
    if (value != NULL) g_object_unref(value);
    request_free(r);
}

static void work_script(NucleusWebView *view, gpointer data) {
    Request *r = data;
    webkit_web_view_evaluate_javascript(view->web_view, r->text, -1, NULL, NULL, NULL, on_script_done, r);
}

static void gone_script(jlong handle, gpointer data) {
    Request *r = data;
    webview_call_js_result(handle, r->request_id, NULL);
    request_free(r);
}

JNIEXPORT void JNICALL BRIDGE(nativeEvaluateJavaScript)(JNIEnv *env, jclass clazz, jlong handle, jlong request_id,
                                                       jstring script) {
    (void)clazz;
    Request *r = request_new(handle, request_id);
    // A lone surrogate in a string literal travels as its escape: the literal gives it back.
    r->text = webview_utf8(env, script, TRUE);
    if (r->text == NULL) {
        gone_script(handle, r);
        return;
    }
    // The request owns itself from here: answered (and freed) by WebKit or by gone_script.
    webview_with_view(handle, work_script, gone_script, r, NULL);
}

/* ── Cookies ──────────────────────────────────────────────────────────── */

static WebKitWebsiteDataManager *data_manager(NucleusWebView *view) {
    return webkit_web_view_get_website_data_manager(view->web_view);
}

static void cookie_json(GString *out, SoupCookie *cookie) {
    GDateTime *expires = soup_cookie_get_expires(cookie);
    const char *same_site = "Lax";
    switch (soup_cookie_get_same_site_policy(cookie)) {
        case SOUP_SAME_SITE_POLICY_NONE: same_site = "None"; break;
        case SOUP_SAME_SITE_POLICY_STRICT: same_site = "Strict"; break;
        default: break;
    }
    g_string_append(out, "{\"name\":");
    webview_json_append(out, soup_cookie_get_name(cookie));
    g_string_append(out, ",\"value\":");
    webview_json_append(out, soup_cookie_get_value(cookie));
    g_string_append(out, ",\"domain\":");
    webview_json_append(out, soup_cookie_get_domain(cookie));
    g_string_append(out, ",\"path\":");
    const char *path = soup_cookie_get_path(cookie);
    webview_json_append(out, path != NULL && path[0] != '\0' ? path : "/");
    g_string_append_printf(out, ",\"secure\":%s,\"httpOnly\":%s,\"sessionOnly\":%s,\"expiresDate\":%lld,\"sameSite\":\"%s\"}",
                           soup_cookie_get_secure(cookie) ? "true" : "false",
                           soup_cookie_get_http_only(cookie) ? "true" : "false", expires == NULL ? "true" : "false",
                           expires != NULL ? (long long)g_date_time_to_unix(expires) * 1000LL : 0LL, same_site);
}

static void on_cookies_got(GObject *source, GAsyncResult *result, gpointer data) {
    Request *r = data;
    GError *error = NULL;
    GList *cookies = webkit_cookie_manager_get_cookies_finish(WEBKIT_COOKIE_MANAGER(source), result, &error);
    if (error != NULL) {
        webview_call_cookies(r->handle, r->request_id, NULL);
        g_error_free(error);
    } else {
        GString *json = g_string_new("[");
        for (GList *l = cookies; l != NULL; l = l->next) {
            if (l != cookies) g_string_append_c(json, ',');
            cookie_json(json, l->data);
        }
        g_string_append_c(json, ']');
        webview_call_cookies(r->handle, r->request_id, json->str);
        g_string_free(json, TRUE);
    }
    g_list_free_full(cookies, (GDestroyNotify)soup_cookie_free);
    request_free(r);
}

static void work_get_cookies(NucleusWebView *view, gpointer data) {
    Request *r = data;
    WebKitCookieManager *cm = webkit_website_data_manager_get_cookie_manager(data_manager(view));
    webkit_cookie_manager_get_cookies(cm, r->text, NULL, on_cookies_got, r);
}

static void gone_cookies(jlong handle, gpointer data) {
    Request *r = data;
    webview_call_cookies(handle, r->request_id, NULL);
    request_free(r);
}

JNIEXPORT void JNICALL BRIDGE(nativeGetCookies)(JNIEnv *env, jclass clazz, jlong handle, jlong request_id, jstring url) {
    (void)clazz;
    Request *r = request_new(handle, request_id);
    r->text = webview_utf8(env, url, FALSE);
    if (r->text == NULL) {
        gone_cookies(handle, r);
        return;
    }
    webview_with_view(handle, work_get_cookies, gone_cookies, r, NULL);
}

/* Answers "" once WebKit stored the cookie, null when it refused it. */
static void on_cookie_added(GObject *source, GAsyncResult *result, gpointer data) {
    Request *r = data;
    GError *error = NULL;
    gboolean ok = webkit_cookie_manager_add_cookie_finish(WEBKIT_COOKIE_MANAGER(source), result, &error);
    if (error != NULL) g_error_free(error);
    webview_call_cookies(r->handle, r->request_id, ok ? "" : NULL);
    request_free(r);
}

static void work_set_cookie(NucleusWebView *view, gpointer data) {
    Request *r = data;
    SoupCookie *cookie = soup_cookie_new(r->name, r->value, r->domain != NULL ? r->domain : "",
                                         r->path != NULL && r->path[0] != '\0' ? r->path : "/", -1);
    if (cookie == NULL) {
        gone_cookies(r->handle, r);
        return;
    }
    soup_cookie_set_secure(cookie, r->secure);
    soup_cookie_set_http_only(cookie, r->http_only);
    if (r->expires_ms > 0) {
        GDateTime *dt = g_date_time_new_from_unix_utc(r->expires_ms / 1000);
        if (dt != NULL) {
            soup_cookie_set_expires(cookie, dt);
            g_date_time_unref(dt);
        }
    }
    if (r->same_site != NULL) {
        SoupSameSitePolicy policy = SOUP_SAME_SITE_POLICY_LAX;
        if (g_ascii_strcasecmp(r->same_site, "None") == 0) policy = SOUP_SAME_SITE_POLICY_NONE;
        else if (g_ascii_strcasecmp(r->same_site, "Strict") == 0) policy = SOUP_SAME_SITE_POLICY_STRICT;
        soup_cookie_set_same_site_policy(cookie, policy);
    }
    WebKitCookieManager *cm = webkit_website_data_manager_get_cookie_manager(data_manager(view));
    webkit_cookie_manager_add_cookie(cm, cookie, NULL, on_cookie_added, r);
    soup_cookie_free(cookie);
}

JNIEXPORT void JNICALL BRIDGE(nativeSetCookie)(JNIEnv *env, jclass clazz, jlong handle, jlong request_id, jstring name,
                                              jstring value, jstring domain, jstring path, jboolean secure,
                                              jboolean http_only, jlong expires_ms, jstring same_site) {
    (void)clazz;
    Request *r = request_new(handle, request_id);
    r->name = webview_utf8(env, name, FALSE);
    r->value = webview_utf8(env, value, FALSE);
    r->domain = webview_utf8(env, domain, FALSE);
    r->path = webview_utf8(env, path, FALSE);
    r->same_site = webview_utf8(env, same_site, FALSE);
    r->secure = secure ? TRUE : FALSE;
    r->http_only = http_only ? TRUE : FALSE;
    r->expires_ms = expires_ms;
    if (r->name == NULL || r->value == NULL) {
        gone_cookies(handle, r);
        return;
    }
    webview_with_view(handle, work_set_cookie, gone_cookies, r, NULL);
}

static void on_cookie_deleted(GObject *source, GAsyncResult *result, gpointer data) {
    Request *r = data;
    webkit_cookie_manager_delete_cookie_finish(WEBKIT_COOKIE_MANAGER(source), result, NULL);
    if (--r->remaining == 0) {
        webview_call_cookies(r->handle, r->request_id, "");
        request_free(r);
    }
}

static void on_cookies_to_delete(GObject *source, GAsyncResult *result, gpointer data) {
    Request *r = data;
    WebKitCookieManager *cm = WEBKIT_COOKIE_MANAGER(source);
    GError *error = NULL;
    GList *cookies = webkit_cookie_manager_get_cookies_finish(cm, result, &error);
    if (error != NULL) {
        g_error_free(error);
        webview_call_cookies(r->handle, r->request_id, NULL);
        request_free(r);
        return;
    }
    // One more than the deletions, dropped below, so the answer waits for the last of them.
    r->remaining = 1;
    for (GList *l = cookies; l != NULL; l = l->next) {
        r->remaining++;
        webkit_cookie_manager_delete_cookie(cm, l->data, NULL, on_cookie_deleted, r);
    }
    g_list_free_full(cookies, (GDestroyNotify)soup_cookie_free);
    if (--r->remaining == 0) {
        webview_call_cookies(r->handle, r->request_id, "");
        request_free(r);
    }
}

static void on_data_cleared(GObject *source, GAsyncResult *result, gpointer data) {
    Request *r = data;
    GError *error = NULL;
    gboolean ok = webkit_website_data_manager_clear_finish(WEBKIT_WEBSITE_DATA_MANAGER(source), result, &error);
    if (error != NULL) g_error_free(error);
    webview_call_cookies(r->handle, r->request_id, ok ? "" : NULL);
    request_free(r);
}

static void work_remove_cookies(NucleusWebView *view, gpointer data) {
    Request *r = data;
    WebKitWebsiteDataManager *dm = data_manager(view);
    if (r->all) {
        webkit_website_data_manager_clear(dm, WEBKIT_WEBSITE_DATA_COOKIES, 0, NULL, on_data_cleared, r);
    } else {
        webkit_cookie_manager_get_cookies(webkit_website_data_manager_get_cookie_manager(dm), r->text, NULL,
                                          on_cookies_to_delete, r);
    }
}

/* Removes the cookies [url] would carry, or every cookie of the store when [url] is null; answers once done. */
JNIEXPORT void JNICALL BRIDGE(nativeRemoveCookies)(JNIEnv *env, jclass clazz, jlong handle, jlong request_id,
                                                  jstring url) {
    (void)clazz;
    Request *r = request_new(handle, request_id);
    r->all = url == NULL;
    r->text = webview_utf8(env, url, FALSE);
    webview_with_view(handle, work_remove_cookies, gone_cookies, r, NULL);
}

/* ── Capture ──────────────────────────────────────────────────────────── */

static cairo_status_t png_append(void *closure, const unsigned char *data, unsigned int length) {
    g_byte_array_append(closure, data, length);
    return CAIRO_STATUS_SUCCESS;
}

static void on_snapshot(GObject *source, GAsyncResult *result, gpointer data) {
    Request *r = data;
    GError *error = NULL;
    cairo_surface_t *surface = webkit_web_view_get_snapshot_finish(WEBKIT_WEB_VIEW(source), result, &error);
    GByteArray *png = g_byte_array_new();
    if (error == NULL && surface != NULL) cairo_surface_write_to_png_stream(surface, png_append, png);
    if (surface != NULL) cairo_surface_destroy(surface);
    if (error != NULL) g_error_free(error);
    webview_call_screenshot(r->handle, r->request_id, png->len > 0 ? png->data : NULL, png->len);
    g_byte_array_free(png, TRUE);
    request_free(r);
}

static void gone_snapshot(jlong handle, gpointer data) {
    Request *r = data;
    webview_call_screenshot(handle, r->request_id, NULL, 0);
    request_free(r);
}

static void work_snapshot(NucleusWebView *view, gpointer data) {
    if (!gtk_widget_get_realized(GTK_WIDGET(view->web_view))) {
        gone_snapshot(view->handle, data);
        return;
    }
    webkit_web_view_get_snapshot(view->web_view, WEBKIT_SNAPSHOT_REGION_VISIBLE, WEBKIT_SNAPSHOT_OPTIONS_NONE, NULL,
                                 on_snapshot, data);
}

/* A PNG of the visible page, or null. */
JNIEXPORT void JNICALL BRIDGE(nativeCaptureScreenshot)(JNIEnv *env, jclass clazz, jlong handle, jlong request_id) {
    (void)env;
    (void)clazz;
    webview_with_view(handle, work_snapshot, gone_snapshot, request_new(handle, request_id), NULL);
}
