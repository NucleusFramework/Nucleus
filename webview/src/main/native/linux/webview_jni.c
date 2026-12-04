#include "webview_internal.h"
#include "../../../../../native-common/nucleus_jni.h"

#include <string.h>

static JavaVM *g_jvm = NULL;
static jclass g_bridge = NULL;
static jmethodID g_on_navigate = NULL;
static jmethodID g_on_ipc = NULL;
static jmethodID g_on_js_result = NULL;
static jmethodID g_on_cookies = NULL;
static jmethodID g_on_screenshot = NULL;
static jmethodID g_on_load_error = NULL;
static jmethodID g_on_permission_request = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_jvm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
    jclass local = (*env)->FindClass(env, "dev/nucleusframework/webview/web/linux/WebKitLinuxBridge");
    if (local == NULL) return JNI_ERR;
    g_bridge = (jclass)(*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    g_on_navigate = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnNavigate", "(JLjava/lang/String;)Z");
    g_on_ipc = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnIpcMessage", "(JLjava/lang/String;)V");
    g_on_js_result = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnJsResult", "(JJLjava/lang/String;)V");
    g_on_cookies = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnCookiesResult", "(JJLjava/lang/String;)V");
    g_on_screenshot = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnScreenshotResult", "(JJ[B)V");
    g_on_load_error = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnLoadError", "(JJILjava/lang/String;)V");
    g_on_permission_request =
        (*env)->GetStaticMethodID(env, g_bridge, "nativeOnPermissionRequest", "(JJLjava/lang/String;I)Z");
    if (!g_on_navigate || !g_on_ipc || !g_on_js_result || !g_on_cookies || !g_on_screenshot || !g_on_load_error ||
        !g_on_permission_request) {
        nucleus_jni_clear_exception(env);
        return JNI_ERR;
    }
    return JNI_VERSION_1_8;
}

JNIEnv *webview_env(void) {
    if (g_jvm == NULL) return NULL;
    JNIEnv *env = NULL;
    jint status = (*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_8);
    if (status == JNI_EDETACHED) {
        // Callbacks come on the GTK thread, which the JVM knows on Tao; attach as a daemon so a
        // foreign thread never keeps the JVM alive.
        if ((*g_jvm)->AttachCurrentThreadAsDaemon(g_jvm, (void **)&env, NULL) != JNI_OK) return NULL;
    } else if (status != JNI_OK) {
        return NULL;
    }
    return env;
}

/* ── Strings ──────────────────────────────────────────────────────────── */

/*
 * Strings cross as UTF-16 (GetStringRegion / NewString): the modified UTF-8 of
 * GetStringUTFChars / NewStringUTF turned astral characters into garbage and cut a string at
 * U+0000.
 */
static void append_code_point(GString *out, gunichar c) {
    gchar buf[6];
    gint n = g_unichar_to_utf8(c, buf);
    g_string_append_len(out, buf, n);
}

gchar *webview_utf8(JNIEnv *env, jstring s, gboolean escape_lone) {
    if (s == NULL) return NULL;
    jsize length = (*env)->GetStringLength(env, s);
    GString *out = g_string_sized_new((gsize)length + 1);
    if (length > 0) {
        jchar *units = g_malloc((gsize)length * sizeof(jchar));
        (*env)->GetStringRegion(env, s, 0, length, units);
        for (jsize i = 0; i < length; i++) {
            jchar c = units[i];
            if (c >= 0xD800 && c <= 0xDBFF && i + 1 < length && units[i + 1] >= 0xDC00 && units[i + 1] <= 0xDFFF) {
                append_code_point(out, 0x10000 + (((gunichar)c - 0xD800) << 10) + ((gunichar)units[i + 1] - 0xDC00));
                i++;
            } else if (c >= 0xD800 && c <= 0xDFFF) {
                // UTF-8 cannot carry it. In a script, the escape gives a string literal that very
                // unit back; elsewhere it becomes U+FFFD, as a browser decodes it.
                if (escape_lone) {
                    g_string_append_printf(out, "\\u%04X", (unsigned)c);
                } else {
                    append_code_point(out, 0xFFFD);
                }
            } else {
                append_code_point(out, c);
            }
        }
        g_free(units);
    }
    return g_string_free(out, FALSE);
}

jstring webview_jstring(JNIEnv *env, const gchar *utf8) {
    if (utf8 == NULL) return NULL;
    gsize length = strlen(utf8);
    jchar *units = g_malloc((length + 1) * sizeof(jchar) * 2);
    gsize n = 0;
    const gchar *p = utf8;
    const gchar *end = utf8 + length;
    while (p < end) {
        gunichar c = g_utf8_get_char_validated(p, end - p);
        if (c == (gunichar)-1 || c == (gunichar)-2) {
            units[n++] = 0xFFFD; // invalid byte: replaced, as a browser decodes it
            p++;
            continue;
        }
        if (c >= 0x10000) {
            c -= 0x10000;
            units[n++] = (jchar)(0xD800 + (c >> 10));
            units[n++] = (jchar)(0xDC00 + (c & 0x3FF));
        } else {
            units[n++] = (jchar)c;
        }
        p = g_utf8_next_char(p);
    }
    jstring out = (*env)->NewString(env, units, (jsize)n);
    g_free(units);
    return out;
}

void webview_json_append(GString *out, const gchar *utf8) {
    g_string_append_c(out, '"');
    for (const guchar *p = (const guchar *)(utf8 != NULL ? utf8 : ""); *p != 0; p++) {
        guchar c = *p;
        switch (c) {
            case '"': g_string_append(out, "\\\""); break;
            case '\\': g_string_append(out, "\\\\"); break;
            case '\n': g_string_append(out, "\\n"); break;
            case '\r': g_string_append(out, "\\r"); break;
            case '\t': g_string_append(out, "\\t"); break;
            default:
                if (c < 0x20) {
                    g_string_append_printf(out, "\\u%04x", c);
                } else {
                    g_string_append_c(out, (gchar)c);
                }
        }
    }
    g_string_append_c(out, '"');
}

/* ── Callbacks ────────────────────────────────────────────────────────── */

gboolean webview_call_navigate(jlong handle, const gchar *url) {
    JNIEnv *env = webview_env();
    if (env == NULL) return TRUE;
    jstring jurl = webview_jstring(env, url);
    jboolean allow = (*env)->CallStaticBooleanMethod(env, g_bridge, g_on_navigate, handle, jurl);
    if (jurl != NULL) (*env)->DeleteLocalRef(env, jurl);
    // A listener that throws allows the navigation (the Kotlin side already logs and allows).
    if (nucleus_jni_clear_exception(env)) return TRUE;
    return allow ? TRUE : FALSE;
}

static void call_string(jmethodID method, jlong handle, const gchar *s) {
    JNIEnv *env = webview_env();
    if (env == NULL) return;
    jstring js = webview_jstring(env, s);
    nucleus_jni_clear_exception(env); // OutOfMemoryError: deliver null instead
    (*env)->CallStaticVoidMethod(env, g_bridge, method, handle, js);
    if (js != NULL) (*env)->DeleteLocalRef(env, js);
    nucleus_jni_clear_exception(env);
}

static void call_request(jmethodID method, jlong handle, jlong request_id, const gchar *s) {
    JNIEnv *env = webview_env();
    if (env == NULL) return;
    jstring js = webview_jstring(env, s);
    nucleus_jni_clear_exception(env); // OutOfMemoryError: answer null instead
    (*env)->CallStaticVoidMethod(env, g_bridge, method, handle, request_id, js);
    if (js != NULL) (*env)->DeleteLocalRef(env, js);
    nucleus_jni_clear_exception(env);
}

void webview_call_ipc(jlong handle, const gchar *json) {
    call_string(g_on_ipc, handle, json);
}

void webview_call_js_result(jlong handle, jlong request_id, const gchar *json) {
    call_request(g_on_js_result, handle, request_id, json);
}

void webview_call_cookies(jlong handle, jlong request_id, const gchar *json) {
    call_request(g_on_cookies, handle, request_id, json);
}

void webview_call_screenshot(jlong handle, jlong request_id, const guint8 *png, gsize length) {
    JNIEnv *env = webview_env();
    if (env == NULL) return;
    jbyteArray bytes = NULL;
    if (png != NULL && length > 0) {
        bytes = (*env)->NewByteArray(env, (jsize)length);
        if (bytes != NULL) (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)length, (const jbyte *)png);
        nucleus_jni_clear_exception(env); // OutOfMemoryError: answer null instead
    }
    (*env)->CallStaticVoidMethod(env, g_bridge, g_on_screenshot, handle, request_id, bytes);
    if (bytes != NULL) (*env)->DeleteLocalRef(env, bytes);
    nucleus_jni_clear_exception(env);
}

void webview_call_load_error(jlong handle, gint64 navigation, gint code, const gchar *description) {
    JNIEnv *env = webview_env();
    if (env == NULL) return;
    jstring jdescription = webview_jstring(env, description != NULL ? description : "");
    (*env)->CallStaticVoidMethod(env, g_bridge, g_on_load_error, handle, (jlong)navigation, (jint)code, jdescription);
    if (jdescription != NULL) (*env)->DeleteLocalRef(env, jdescription);
    nucleus_jni_clear_exception(env);
}

gboolean webview_call_permission_request(jlong handle, jlong request_id, const gchar *origin, jint resources) {
    JNIEnv *env = webview_env();
    if (env == NULL) return FALSE;
    jstring jorigin = webview_jstring(env, origin != NULL ? origin : "");
    if (nucleus_jni_clear_exception(env)) {
        if (jorigin != NULL) (*env)->DeleteLocalRef(env, jorigin);
        return FALSE;
    }
    jboolean handled = (*env)->CallStaticBooleanMethod(env, g_bridge, g_on_permission_request, handle, request_id,
                                                       jorigin, resources);
    if (jorigin != NULL) (*env)->DeleteLocalRef(env, jorigin);
    if (nucleus_jni_clear_exception(env)) return FALSE;
    return handled ? TRUE : FALSE;
}
