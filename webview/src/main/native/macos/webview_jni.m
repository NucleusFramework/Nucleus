#include "webview_internal.h"
#include "../../../../../native-common/nucleus_jni.h"

static JavaVM *g_jvm = NULL;
static jclass g_bridge = NULL;
static jmethodID g_on_navigate = NULL;
static jmethodID g_on_ipc = NULL;
static jmethodID g_on_js_result = NULL;
static jmethodID g_on_cookies = NULL;
static jmethodID g_on_screenshot = NULL;
static jmethodID g_on_load_error = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_jvm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
    jclass local = (*env)->FindClass(env, "dev/nucleusframework/webview/web/macos/WebKitMacOsBridge");
    if (local == NULL) return JNI_ERR;
    g_bridge = (jclass)(*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    g_on_navigate = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnNavigate", "(JLjava/lang/String;)Z");
    g_on_ipc = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnIpcMessage", "(JLjava/lang/String;)V");
    g_on_js_result = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnJsResult", "(JJLjava/lang/String;)V");
    g_on_cookies = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnCookiesResult", "(JJLjava/lang/String;)V");
    g_on_screenshot = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnScreenshotResult", "(JJ[B)V");
    g_on_load_error = (*env)->GetStaticMethodID(env, g_bridge, "nativeOnLoadError", "(JJILjava/lang/String;)V");
    if (!g_on_navigate || !g_on_ipc || !g_on_js_result || !g_on_cookies || !g_on_screenshot || !g_on_load_error) {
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
        // WebKit calls back on the main thread, which the JVM already knows on Tao; attach
        // as a daemon so a foreign thread never keeps the JVM alive.
        if ((*g_jvm)->AttachCurrentThreadAsDaemon(g_jvm, (void **)&env, NULL) != JNI_OK) return NULL;
    } else if (status != JNI_OK) {
        return NULL;
    }
    return env;
}

/*
 * Strings cross as UTF-16 (GetStringRegion / NewString): the modified UTF-8 of
 * GetStringUTFChars / NewStringUTF turned astral characters into garbage and cut a string at
 * U+0000.
 */
NSString *webview_ns_string(JNIEnv *env, jstring s) {
    if (s == NULL) return nil;
    jsize length = (*env)->GetStringLength(env, s);
    if (length == 0) return @"";
    unichar *chars = malloc((size_t)length * sizeof(unichar));
    if (chars == NULL) return nil;
    (*env)->GetStringRegion(env, s, 0, length, (jchar *)chars);
    return [[NSString alloc] initWithCharactersNoCopy:chars length:(NSUInteger)length freeWhenDone:YES];
}

jstring webview_j_string(JNIEnv *env, NSString *s) {
    if (s == nil) return NULL;
    NSUInteger length = s.length;
    if (length == 0) return (*env)->NewString(env, NULL, 0);
    unichar *chars = malloc(length * sizeof(unichar));
    if (chars == NULL) return NULL;
    [s getCharacters:chars range:NSMakeRange(0, length)];
    jstring out = (*env)->NewString(env, (const jchar *)chars, (jsize)length);
    free(chars);
    return out;
}

NSString *webview_json_string(NSString *s) {
    static const char hex[] = "0123456789abcdef";
    NSUInteger length = s.length;
    unichar *in = malloc((length + 1) * sizeof(unichar));
    // Worst case: every unit becomes \u00XX (6 units), plus the quotes.
    unichar *out = malloc((length * 6 + 2) * sizeof(unichar));
    if (in == NULL || out == NULL) {
        free(in);
        free(out);
        return @"\"\"";
    }
    [s getCharacters:in range:NSMakeRange(0, length)];
    NSUInteger n = 0;
    out[n++] = '"';
    for (NSUInteger i = 0; i < length; i++) {
        unichar c = in[i];
        switch (c) {
            case '"': out[n++] = '\\'; out[n++] = '"'; break;
            case '\\': out[n++] = '\\'; out[n++] = '\\'; break;
            case '\n': out[n++] = '\\'; out[n++] = 'n'; break;
            case '\r': out[n++] = '\\'; out[n++] = 'r'; break;
            case '\t': out[n++] = '\\'; out[n++] = 't'; break;
            case '\b': out[n++] = '\\'; out[n++] = 'b'; break;
            case '\f': out[n++] = '\\'; out[n++] = 'f'; break;
            default:
                // U+2028 / U+2029 are escaped too: they end a line in older JavaScript.
                if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                    out[n++] = '\\';
                    out[n++] = 'u';
                    out[n++] = (unichar)hex[(c >> 12) & 0xF];
                    out[n++] = (unichar)hex[(c >> 8) & 0xF];
                    out[n++] = (unichar)hex[(c >> 4) & 0xF];
                    out[n++] = (unichar)hex[c & 0xF];
                } else {
                    out[n++] = c;
                }
        }
    }
    out[n++] = '"';
    free(in);
    return [[NSString alloc] initWithCharactersNoCopy:out length:n freeWhenDone:YES];
}

BOOL webview_call_navigate(jlong handle, NSString *url) {
    JNIEnv *env = webview_env();
    if (env == NULL) return YES;
    jstring jurl = webview_j_string(env, url);
    jboolean allow = (*env)->CallStaticBooleanMethod(env, g_bridge, g_on_navigate, handle, jurl);
    if (jurl != NULL) (*env)->DeleteLocalRef(env, jurl);
    // A listener that throws allows the navigation (the Kotlin side already logs and allows).
    if (nucleus_jni_clear_exception(env)) return YES;
    return allow ? YES : NO;
}

void webview_call_ipc(jlong handle, NSString *message) {
    JNIEnv *env = webview_env();
    if (env == NULL) return;
    jstring jmsg = webview_j_string(env, message);
    (*env)->CallStaticVoidMethod(env, g_bridge, g_on_ipc, handle, jmsg);
    if (jmsg != NULL) (*env)->DeleteLocalRef(env, jmsg);
    nucleus_jni_clear_exception(env);
}

void webview_call_js_result(jlong handle, jlong requestId, NSString *json) {
    JNIEnv *env = webview_env();
    if (env == NULL) return;
    jstring jjson = webview_j_string(env, json);
    (*env)->CallStaticVoidMethod(env, g_bridge, g_on_js_result, handle, requestId, jjson);
    if (jjson != NULL) (*env)->DeleteLocalRef(env, jjson);
    nucleus_jni_clear_exception(env);
}

void webview_call_cookies(jlong handle, jlong requestId, NSString *json) {
    JNIEnv *env = webview_env();
    if (env == NULL) return;
    jstring jjson = webview_j_string(env, json);
    (*env)->CallStaticVoidMethod(env, g_bridge, g_on_cookies, handle, requestId, jjson);
    if (jjson != NULL) (*env)->DeleteLocalRef(env, jjson);
    nucleus_jni_clear_exception(env);
}

void webview_call_screenshot(jlong handle, jlong requestId, NSData *png) {
    JNIEnv *env = webview_env();
    if (env == NULL) return;
    jbyteArray bytes = NULL;
    if (png.length > 0) {
        bytes = (*env)->NewByteArray(env, (jsize)png.length);
        if (bytes != NULL) {
            (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)png.length, (const jbyte *)png.bytes);
        }
        nucleus_jni_clear_exception(env); // OutOfMemoryError: answer null instead
    }
    (*env)->CallStaticVoidMethod(env, g_bridge, g_on_screenshot, handle, requestId, bytes);
    if (bytes != NULL) (*env)->DeleteLocalRef(env, bytes);
    nucleus_jni_clear_exception(env);
}

void webview_call_load_error(jlong handle, int64_t navigation, NSInteger code, NSString *description) {
    JNIEnv *env = webview_env();
    if (env == NULL) return;
    jstring jdescription = webview_j_string(env, description ?: @"");
    (*env)->CallStaticVoidMethod(env, g_bridge, g_on_load_error, handle, (jlong)navigation, (jint)code, jdescription);
    if (jdescription != NULL) (*env)->DeleteLocalRef(env, jdescription);
    nucleus_jni_clear_exception(env);
}
