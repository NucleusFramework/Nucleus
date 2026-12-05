/*
 * JNI plumbing: the callbacks into WebView2WindowsBridge. Strings cross as UTF-16
 * (NewString / GetStringChars), never through NewStringUTF: JNI's "modified UTF-8" is not
 * UTF-8, so astral characters arrived as garbage, U+0000 cut a message short and lone
 * surrogates were replaced.
 */
#include "webview_internal.h"

#include "../../../../../native-common/nucleus_jni.h"

#include <cstdarg>
#include <cstdio>

static JavaVM *g_jvm = nullptr;

void webview_trace(const char *fmt, ...) {
    static const bool enabled = [] {
        char buf[8];
        return GetEnvironmentVariableA("NUCLEUS_WEBVIEW_TRACE", buf, sizeof(buf)) > 0 && buf[0] == '1';
    }();
    if (!enabled) return;
    va_list args;
    va_start(args, fmt);
    fprintf(stderr, "[webview %lu] ", GetCurrentThreadId());
    vfprintf(stderr, fmt, args);
    fputc(10, stderr);
    fflush(stderr);
    va_end(args);
}
static jclass g_bridge = nullptr;
static jmethodID g_onNavigate = nullptr;
static jmethodID g_onIpc = nullptr;
static jmethodID g_onJsResult = nullptr;
static jmethodID g_onCookies = nullptr;
static jmethodID g_onScreenshot = nullptr;
static jmethodID g_onCreateFailed = nullptr;
static jmethodID g_onLoadError = nullptr;

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_jvm = vm;
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
    /* Resolved here, with the loader of the class that loaded this library: a lookup from a
     * callback thread would use whatever loader that thread has. */
    jclass local = env->FindClass("dev/nucleusframework/webview/web/windows/WebView2WindowsBridge");
    if (!local) {
        nucleus_jni_clear_exception(env);
        return JNI_VERSION_1_8;
    }
    g_bridge = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    g_onNavigate = env->GetStaticMethodID(g_bridge, "nativeOnNavigate", "(JLjava/lang/String;)Z");
    g_onIpc = env->GetStaticMethodID(g_bridge, "nativeOnIpcMessage", "(JLjava/lang/String;)V");
    g_onJsResult = env->GetStaticMethodID(g_bridge, "nativeOnJsResult", "(JJLjava/lang/String;)V");
    g_onCookies = env->GetStaticMethodID(g_bridge, "nativeOnCookiesResult", "(JJLjava/lang/String;)V");
    g_onScreenshot = env->GetStaticMethodID(g_bridge, "nativeOnScreenshotResult", "(JJ[B)V");
    g_onCreateFailed = env->GetStaticMethodID(g_bridge, "nativeOnCreateFailed", "(JI)V");
    g_onLoadError = env->GetStaticMethodID(g_bridge, "nativeOnLoadError", "(JJILjava/lang/String;)V");
    nucleus_jni_clear_exception(env);
    return JNI_VERSION_1_8;
}

JNIEnv *webview_env(void) {
    if (!g_jvm) return nullptr;
    JNIEnv *env = nullptr;
    jint st = g_jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_8);
    if (st == JNI_EDETACHED) {
        if (g_jvm->AttachCurrentThreadAsDaemon(reinterpret_cast<void **>(&env), nullptr) != 0) return nullptr;
    } else if (st != JNI_OK) {
        return nullptr;
    }
    return env;
}

std::wstring webview_jstring(JNIEnv *env, jstring s) {
    if (!s) return {};
    jsize len = env->GetStringLength(s);
    std::wstring out(static_cast<size_t>(len), L'\0');
    if (len > 0) env->GetStringRegion(s, 0, len, reinterpret_cast<jchar *>(out.data()));
    return out;
}

jstring webview_new_string(JNIEnv *env, const std::wstring &s) {
    return env->NewString(reinterpret_cast<const jchar *>(s.data()), static_cast<jsize>(s.size()));
}

static jstring newStringOrNull(JNIEnv *env, const wchar_t *s) {
    if (!s) return nullptr;
    return env->NewString(reinterpret_cast<const jchar *>(s), static_cast<jsize>(wcslen(s)));
}

void webview_on_js_result(jlong handle, jlong requestId, const wchar_t *json) {
    JNIEnv *env = webview_env();
    if (!env || !g_onJsResult) return;
    jstring j = newStringOrNull(env, json);
    env->CallStaticVoidMethod(g_bridge, g_onJsResult, handle, requestId, j);
    if (j) env->DeleteLocalRef(j);
    nucleus_jni_clear_exception(env);
}

void webview_on_ipc(jlong handle, const wchar_t *message) {
    JNIEnv *env = webview_env();
    if (!env || !g_onIpc || !message) return;
    jstring j = newStringOrNull(env, message);
    env->CallStaticVoidMethod(g_bridge, g_onIpc, handle, j);
    if (j) env->DeleteLocalRef(j);
    nucleus_jni_clear_exception(env);
}

bool webview_on_navigate(jlong handle, const std::wstring &url) {
    JNIEnv *env = webview_env();
    if (!env || !g_onNavigate) return true;
    jstring j = webview_new_string(env, url);
    jboolean allow = env->CallStaticBooleanMethod(g_bridge, g_onNavigate, handle, j);
    env->DeleteLocalRef(j);
    if (nucleus_jni_clear_exception(env)) return true;
    return allow == JNI_TRUE;
}

void webview_on_cookies(jlong handle, jlong requestId, const std::wstring *json) {
    JNIEnv *env = webview_env();
    if (!env || !g_onCookies) return;
    jstring j = json ? webview_new_string(env, *json) : nullptr;
    env->CallStaticVoidMethod(g_bridge, g_onCookies, handle, requestId, j);
    if (j) env->DeleteLocalRef(j);
    nucleus_jni_clear_exception(env);
}

void webview_on_screenshot(jlong handle, jlong requestId, const std::vector<BYTE> *png) {
    JNIEnv *env = webview_env();
    if (!env || !g_onScreenshot) return;
    jbyteArray arr = nullptr;
    if (png && !png->empty()) {
        arr = env->NewByteArray(static_cast<jsize>(png->size()));
        if (arr) {
            env->SetByteArrayRegion(arr, 0, static_cast<jsize>(png->size()),
                                    reinterpret_cast<const jbyte *>(png->data()));
        }
        nucleus_jni_clear_exception(env);
    }
    env->CallStaticVoidMethod(g_bridge, g_onScreenshot, handle, requestId, arr);
    if (arr) env->DeleteLocalRef(arr);
    nucleus_jni_clear_exception(env);
}

void webview_on_create_failed(jlong handle, HRESULT hr) {
    JNIEnv *env = webview_env();
    if (!env || !g_onCreateFailed) return;
    env->CallStaticVoidMethod(g_bridge, g_onCreateFailed, handle, static_cast<jint>(hr));
    nucleus_jni_clear_exception(env);
}

void webview_on_load_error(jlong handle, jlong navigation, int code, const wchar_t *description) {
    JNIEnv *env = webview_env();
    if (!env || !g_onLoadError) return;
    jstring j = newStringOrNull(env, description);
    env->CallStaticVoidMethod(g_bridge, g_onLoadError, handle, navigation, static_cast<jint>(code), j);
    if (j) env->DeleteLocalRef(j);
    nucleus_jni_clear_exception(env);
}
