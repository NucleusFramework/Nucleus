/*
 * nucleus_tao_dnd.c — Inbound OS drag-and-drop for the Tao Windows backend.
 *
 * Implements an IDropTarget COM object registered on the Tao-owned HWND via
 * RegisterDragDrop, and forwards the four DnD callbacks (DragEnter, DragOver,
 * DragLeave, Drop) to a Java object passed at registration time.
 *
 * Accepted data (#930): files (CF_HDROP), text (CF_UNICODETEXT, else CF_TEXT)
 * and a URL (UniformResourceLocatorW, else UniformResourceLocator) — what a
 * browser offers for a dragged link or image. Each is forwarded separately;
 * Kotlin decides what a drop target sees.
 *
 * Linked libraries: kernel32.lib user32.lib ole32.lib oleaut32.lib uuid.lib shell32.lib
 *
 * Threading: RegisterDragDrop / RevokeDragDrop must run on the thread that
 * owns the HWND, which is the Tao event-loop thread (= the Compose dispatcher
 * thread). OleInitialize is called per registration; reference-counted, safe
 * to nest with anything Tao does internally.
 */

#define COBJMACROS
#define CINTERFACE
#define INITGUID

#include <jni.h>
#include "../jni/nucleus_window_runtime_jni.h"
#include "../../../../../native-common/nucleus_jni.h"
#include <windows.h>
#include <objbase.h>
#include <ole2.h>
#include <oleidl.h>
#include <shlobj.h>
#include <stdint.h>
#include <stddef.h>

/* /NODEFAULTLIB support */
int _fltused = 0;

#pragma function(memset)
void *memset(void *dest, int c, size_t count) {
    unsigned char *p = (unsigned char *)dest;
    while (count--) *p++ = (unsigned char)c;
    return dest;
}

#pragma function(memcpy)
void *memcpy(void *dest, const void *src, size_t count) {
    unsigned char *d = (unsigned char *)dest;
    const unsigned char *s = (const unsigned char *)src;
    while (count--) *d++ = *s++;
    return dest;
}

int memcmp(const void *a, const void *b, size_t count) {
    const unsigned char *p = (const unsigned char *)a;
    const unsigned char *q = (const unsigned char *)b;
    while (count--) {
        if (*p != *q) return (int)*p - (int)*q;
        p++; q++;
    }
    return 0;
}

/* DllMain stub for /NODEFAULTLIB linking. */
BOOL WINAPI DllMain(HINSTANCE h, DWORD r, LPVOID v) { (void)h; (void)r; (void)v; return TRUE; }

/* ---------------------------------------------------------------------- */

static JavaVM *g_vm = NULL;

/* Cached Kotlin callback class + methods (resolved on first register). */
static jclass    g_callback_class       = NULL; /* GlobalRef */
static jmethodID g_method_on_enter      = NULL; /* (JIIIZ)I  hwnd, x, y, keyState, hasData → effect */
static jmethodID g_method_on_over       = NULL; /* (JIIIZ)I */
static jmethodID g_method_on_leave      = NULL; /* (J)V */
static jmethodID g_method_on_drop       = NULL; /* (JIII[String;String;[String;)I  hwnd, x, y, keyState, files, text, uris → effect */
static jmethodID g_method_on_data       = NULL; /* (J[String;String;[String;)V  hwnd, files, text, uris */

/* Registered clipboard formats for a dragged URL (shell's CFSTR_INETURL[W]). */
static CLIPFORMAT g_cf_url_w = 0;
static CLIPFORMAT g_cf_url_a = 0;

#define DROPEFFECT_NONE_LOCAL 0
#define DROPEFFECT_COPY_LOCAL 1

/* ---------------------------------------------------------------------- */
/* IDropTarget implementation                                              */
/* ---------------------------------------------------------------------- */

/* Everything a drag offers, as JNI references (local or global by context). */
typedef struct NucleusDropData {
    jobject files; /* String[] or NULL */
    jobject text;  /* String or NULL */
    jobject uris;  /* String[] or NULL */
} NucleusDropData;

typedef struct NucleusDragPreview {
    LONG refCount;
    LONG ready;
    IStream *stream;
    NucleusDropData data; /* GlobalRefs */
} NucleusDragPreview;

typedef struct NucleusDropTarget {
    IDropTargetVtbl *lpVtbl;
    LONG     refCount;
    HWND     hwnd;
    jobject  callbackRef; /* GlobalRef on the Kotlin callback object */
    BOOL     hasAcceptableData; /* set in DragEnter, used by DragOver */
    BOOL     entered;
    NucleusDragPreview *preview;
} NucleusDropTarget;

static JNIEnv *attach_thread(BOOL *attachedHere) {
    JNIEnv *env = NULL;
    if (!g_vm) { *attachedHere = FALSE; return NULL; }
    jint rc = (*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_8);
    if (rc == JNI_EDETACHED) {
        if ((*g_vm)->AttachCurrentThread(g_vm, (void **)&env, NULL) != 0) {
            *attachedHere = FALSE;
            return NULL;
        }
        *attachedHere = TRUE;
    } else {
        *attachedHere = FALSE;
    }
    return env;
}

static void detach_if_needed(BOOL attachedHere) {
    if (attachedHere && g_vm) (*g_vm)->DetachCurrentThread(g_vm);
}

static void ensure_formats(void) {
    if (!g_cf_url_w) g_cf_url_w = (CLIPFORMAT)RegisterClipboardFormatW(L"UniformResourceLocatorW");
    if (!g_cf_url_a) g_cf_url_a = (CLIPFORMAT)RegisterClipboardFormatW(L"UniformResourceLocator");
}

static BOOL data_has_format(IDataObject *pDataObj, CLIPFORMAT cf) {
    if (!pDataObj || !cf) return FALSE;
    FORMATETC fmt = { cf, NULL, DVASPECT_CONTENT, -1, TYMED_HGLOBAL };
    return IDataObject_QueryGetData(pDataObj, &fmt) == S_OK;
}

/* TRUE if the drag offers anything the Kotlin side can read: files, text or a URL. */
static BOOL data_is_acceptable(IDataObject *pDataObj) {
    return data_has_format(pDataObj, CF_HDROP) ||
           data_has_format(pDataObj, CF_UNICODETEXT) ||
           data_has_format(pDataObj, CF_TEXT) ||
           data_has_format(pDataObj, g_cf_url_w) ||
           data_has_format(pDataObj, g_cf_url_a);
}

/*
 * Reads a NUL-terminated HGLOBAL string format as a Java String. [wide] picks
 * UTF-16 (CF_UNICODETEXT, UniformResourceLocatorW) over the ANSI code page
 * (CF_TEXT, UniformResourceLocator). Reads never run past GlobalSize, since
 * a source is free not to terminate its buffer. Returns NULL when the format
 * is missing or empty. Caller owns the local ref.
 */
static jstring read_string_format(JNIEnv *env, IDataObject *pDataObj, CLIPFORMAT cf, BOOL wide) {
    if (!pDataObj || !cf) return NULL;
    FORMATETC fmt = { cf, NULL, DVASPECT_CONTENT, -1, TYMED_HGLOBAL };
    STGMEDIUM stg = { 0 };
    if (IDataObject_GetData(pDataObj, &fmt, &stg) != S_OK) return NULL;
    jstring result = NULL;
    if (stg.tymed == TYMED_HGLOBAL && stg.hGlobal) {
        SIZE_T size = GlobalSize(stg.hGlobal);
        const void *p = GlobalLock(stg.hGlobal);
        if (p) {
            if (wide) {
                const WCHAR *w = (const WCHAR *)p;
                SIZE_T max = size / sizeof(WCHAR), n = 0;
                while (n < max && w[n]) n++;
                if (n > 0 && n <= 0x7FFFFFFF) result = (*env)->NewString(env, (const jchar *)w, (jsize)n);
            } else {
                const char *a = (const char *)p;
                SIZE_T n = 0;
                while (n < size && a[n]) n++;
                if (n > 0 && n <= 0x7FFFFFFF) {
                    int wn = MultiByteToWideChar(CP_ACP, 0, a, (int)n, NULL, 0);
                    WCHAR *buf = wn > 0
                        ? (WCHAR *)HeapAlloc(GetProcessHeap(), 0, (SIZE_T)wn * sizeof(WCHAR))
                        : NULL;
                    if (buf) {
                        MultiByteToWideChar(CP_ACP, 0, a, (int)n, buf, wn);
                        result = (*env)->NewString(env, (const jchar *)buf, (jsize)wn);
                        HeapFree(GetProcessHeap(), 0, buf);
                    }
                }
            }
            GlobalUnlock(stg.hGlobal);
        }
    }
    ReleaseStgMedium(&stg);
    return result;
}

static jstring extract_text(JNIEnv *env, IDataObject *pDataObj) {
    jstring text = read_string_format(env, pDataObj, CF_UNICODETEXT, TRUE);
    return text ? text : read_string_format(env, pDataObj, CF_TEXT, FALSE);
}

/* A URL offered through UniformResourceLocator[W], as a one-element String[]. */
static jobjectArray extract_uris(JNIEnv *env, IDataObject *pDataObj) {
    jstring url = read_string_format(env, pDataObj, g_cf_url_w, TRUE);
    if (!url) url = read_string_format(env, pDataObj, g_cf_url_a, FALSE);
    if (!url) return NULL;
    jobjectArray result = NULL;
    jclass strClass = (*env)->FindClass(env, "java/lang/String");
    if (strClass) {
        result = (*env)->NewObjectArray(env, 1, strClass, url);
        (*env)->DeleteLocalRef(env, strClass);
    }
    (*env)->DeleteLocalRef(env, url);
    return result;
}

/* Extracts file paths from a CF_HDROP IDataObject. Returns a Java String[]
 * (NewObjectArray) or NULL on failure. Caller owns the local ref. */
static jobjectArray extract_hdrop(JNIEnv *env, HGLOBAL handle) {
    jobjectArray result = NULL;
    HDROP hdrop = (HDROP)handle;
    if (hdrop) {
        UINT count = DragQueryFileW(hdrop, 0xFFFFFFFF, NULL, 0);
        jclass strClass = (*env)->FindClass(env, "java/lang/String");
        if (strClass && count > 0) {
            result = (*env)->NewObjectArray(env, (jsize)count, strClass, NULL);
            if (result) {
                for (UINT i = 0; i < count; ++i) {
                    UINT len = DragQueryFileW(hdrop, i, NULL, 0);
                    if (len == 0) continue;
                    WCHAR *buf = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, (len + 1) * sizeof(WCHAR));
                    if (!buf) continue;
                    DragQueryFileW(hdrop, i, buf, len + 1);
                    jstring js = (*env)->NewString(env, (const jchar *)buf, (jsize)len);
                    if (js) {
                        (*env)->SetObjectArrayElement(env, result, (jsize)i, js);
                        (*env)->DeleteLocalRef(env, js);
                    }
                    HeapFree(GetProcessHeap(), 0, buf);
                }
            }
        }
        if (strClass) (*env)->DeleteLocalRef(env, strClass);
    }
    return result;
}

static jobjectArray extract_files(JNIEnv *env, IDataObject *pDataObj) {
    if (!pDataObj) return NULL;
    FORMATETC fmt = { CF_HDROP, NULL, DVASPECT_CONTENT, -1, TYMED_HGLOBAL };
    STGMEDIUM stg = { 0 };
    if (IDataObject_GetData(pDataObj, &fmt, &stg) != S_OK) return NULL;
    jobjectArray result = extract_hdrop(env, stg.hGlobal);
    ReleaseStgMedium(&stg);
    return result;
}

/* Reads files, text and URL into local refs; a pending JNI exception is dropped. */
static void extract_data(JNIEnv *env, IDataObject *pDataObj, NucleusDropData *out) {
    out->files = extract_files(env, pDataObj);
    nucleus_jni_clear_exception(env);
    out->text = extract_text(env, pDataObj);
    nucleus_jni_clear_exception(env);
    out->uris = extract_uris(env, pDataObj);
    nucleus_jni_clear_exception(env);
}

static void delete_local_data(JNIEnv *env, NucleusDropData *data) {
    if (data->files) (*env)->DeleteLocalRef(env, data->files);
    if (data->text) (*env)->DeleteLocalRef(env, data->text);
    if (data->uris) (*env)->DeleteLocalRef(env, data->uris);
}

static void delete_global_data(JNIEnv *env, NucleusDropData *data) {
    if (data->files) (*env)->DeleteGlobalRef(env, data->files);
    if (data->text) (*env)->DeleteGlobalRef(env, data->text);
    if (data->uris) (*env)->DeleteGlobalRef(env, data->uris);
}

static jobject to_global(JNIEnv *env, jobject local) {
    if (!local) return NULL;
    jobject global = (*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    return global;
}

static void release_preview(NucleusDragPreview *preview) {
    if (!preview || InterlockedDecrement(&preview->refCount) != 0) return;
    if (preview->data.files || preview->data.text || preview->data.uris) {
        BOOL attached = FALSE;
        JNIEnv *env = attach_thread(&attached);
        if (env) delete_global_data(env, &preview->data);
        detach_if_needed(attached);
    }
    HeapFree(GetProcessHeap(), 0, preview);
}

static void clear_preview(NucleusDropTarget *target) {
    NucleusDragPreview *preview = target->preview;
    target->preview = NULL;
    release_preview(preview);
}

static DWORD WINAPI read_preview(LPVOID parameter) {
    NucleusDragPreview *preview = (NucleusDragPreview *)parameter;
    HRESULT initialized = CoInitializeEx(NULL, COINIT_MULTITHREADED);
    if (SUCCEEDED(initialized)) {
        IDataObject *data = NULL;
        HRESULT hr = CoGetInterfaceAndReleaseStream(
            preview->stream, &IID_IDataObject, (void **)&data);
        if (SUCCEEDED(hr)) {
            BOOL attached = FALSE;
            JNIEnv *env = attach_thread(&attached);
            if (env) {
                NucleusDropData local = { 0 };
                extract_data(env, data, &local);
                preview->data.files = to_global(env, local.files);
                preview->data.text = to_global(env, local.text);
                preview->data.uris = to_global(env, local.uris);
                nucleus_jni_clear_exception(env);
            }
            detach_if_needed(attached);
            IDataObject_Release(data);
        }
        CoUninitialize();
    } else {
        IStream_Release(preview->stream);
    }
    InterlockedExchange(&preview->ready, TRUE);
    release_preview(preview);
    return 0;
}

static void start_preview(NucleusDropTarget *target, IDataObject *data) {
    NucleusDragPreview *preview = (NucleusDragPreview *)HeapAlloc(
        GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(NucleusDragPreview));
    if (!preview) return;
    HRESULT hr = CoMarshalInterThreadInterfaceInStream(
        &IID_IDataObject, (IUnknown *)data, &preview->stream);
    if (FAILED(hr)) {
        HeapFree(GetProcessHeap(), 0, preview);
        return;
    }
    preview->refCount = 2;
    HANDLE thread = CreateThread(NULL, 0, read_preview, preview, 0, NULL);
    if (!thread) {
        CoReleaseMarshalData(preview->stream);
        IStream_Release(preview->stream);
        HeapFree(GetProcessHeap(), 0, preview);
        return;
    }
    target->preview = preview;
    CloseHandle(thread);
}

/* Pushes the hover preview to Kotlin; a NULL [data] clears it. */
static void dispatch_data(JNIEnv *env, NucleusDropTarget *target, const NucleusDropData *data) {
    if (g_method_on_data) {
        (*env)->CallVoidMethod(env, target->callbackRef, g_method_on_data,
                              (jlong)(intptr_t)target->hwnd,
                              data ? data->files : NULL,
                              data ? data->text : NULL,
                              data ? data->uris : NULL);
        nucleus_jni_clear_exception(env);
    }
}

static jint dispatch_enter(JNIEnv *env, NucleusDropTarget *target,
                           jint x, jint y, DWORD keyState) {
    target->entered = TRUE;
    if (!g_method_on_enter) return DROPEFFECT_NONE_LOCAL;
    jint effect = (*env)->CallIntMethod(
        env, target->callbackRef, g_method_on_enter,
        (jlong)(intptr_t)target->hwnd, x, y, (jint)keyState, JNI_TRUE);
    return nucleus_jni_clear_exception(env) ? DROPEFFECT_NONE_LOCAL : effect;
}

/* ---- IUnknown ---- */

static HRESULT STDMETHODCALLTYPE NDT_QueryInterface(IDropTarget *self, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IDropTarget)) {
        *ppv = self;
        IDropTarget_AddRef(self);
        return S_OK;
    }
    *ppv = NULL;
    return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE NDT_AddRef(IDropTarget *self) {
    NucleusDropTarget *t = (NucleusDropTarget *)self;
    return (ULONG)InterlockedIncrement(&t->refCount);
}

static ULONG STDMETHODCALLTYPE NDT_Release(IDropTarget *self) {
    NucleusDropTarget *t = (NucleusDropTarget *)self;
    LONG n = InterlockedDecrement(&t->refCount);
    if (n == 0) {
        clear_preview(t);
        if (t->callbackRef && g_vm) {
            BOOL attached = FALSE;
            JNIEnv *env = attach_thread(&attached);
            if (env) (*env)->DeleteGlobalRef(env, t->callbackRef);
            detach_if_needed(attached);
        }
        HeapFree(GetProcessHeap(), 0, t);
    }
    return (ULONG)n;
}

/* ---- IDropTarget ---- */

/* Converts a screen-space POINTL to client (logical-relative) coords for the
 * given HWND. Returns physical pixels with origin = client-area top-left. */
static void to_client(HWND hwnd, POINTL ptl, jint *outX, jint *outY) {
    POINT p = { (LONG)ptl.x, (LONG)ptl.y };
    ScreenToClient(hwnd, &p);
    *outX = (jint)p.x;
    *outY = (jint)p.y;
}

static HRESULT STDMETHODCALLTYPE NDT_DragEnter(
    IDropTarget *self, IDataObject *pDataObj, DWORD grfKeyState, POINTL pt, DWORD *pdwEffect)
{
    NucleusDropTarget *t = (NucleusDropTarget *)self;
    clear_preview(t);
    t->entered = FALSE;
    t->hasAcceptableData = data_is_acceptable(pDataObj);
    if (t->hasAcceptableData) {
        start_preview(t, pDataObj);
    }
    *pdwEffect = t->hasAcceptableData ? DROPEFFECT_COPY : DROPEFFECT_NONE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE NDT_DragOver(
    IDropTarget *self, DWORD grfKeyState, POINTL pt, DWORD *pdwEffect)
{
    NucleusDropTarget *t = (NucleusDropTarget *)self;
    if (!t->hasAcceptableData) {
        *pdwEffect = DROPEFFECT_NONE;
        return S_OK;
    }

    BOOL attached = FALSE;
    JNIEnv *env = attach_thread(&attached);
    if (!env) {
        *pdwEffect = DROPEFFECT_NONE;
        return S_OK;
    }

    jint x, y;
    to_client(t->hwnd, pt, &x, &y);

    jint effect = t->entered ? DROPEFFECT_NONE_LOCAL : DROPEFFECT_COPY_LOCAL;
    if (!t->entered && (!t->preview ||
        InterlockedCompareExchange(&t->preview->ready, 0, 0))) {
        dispatch_data(env, t, t->preview ? &t->preview->data : NULL);
        effect = dispatch_enter(env, t, x, y, grfKeyState);
        clear_preview(t);
    } else if (t->entered && g_method_on_over) {
        effect = (*env)->CallIntMethod(
            env, t->callbackRef, g_method_on_over,
            (jlong)(intptr_t)t->hwnd, x, y, (jint)grfKeyState, JNI_TRUE);
        if (nucleus_jni_clear_exception(env)) {
            effect = DROPEFFECT_NONE_LOCAL;
        }
    }

    detach_if_needed(attached);
    *pdwEffect = (effect == DROPEFFECT_COPY_LOCAL) ? DROPEFFECT_COPY : DROPEFFECT_NONE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE NDT_DragLeave(IDropTarget *self) {
    NucleusDropTarget *t = (NucleusDropTarget *)self;
    BOOL attached = FALSE;
    JNIEnv *env = attach_thread(&attached);
    clear_preview(t);
    if (env) dispatch_data(env, t, NULL);
    if (env && t->entered && g_method_on_leave) {
        (*env)->CallVoidMethod(env, t->callbackRef, g_method_on_leave,
                               (jlong)(intptr_t)t->hwnd);
        nucleus_jni_clear_exception(env);
    }
    detach_if_needed(attached);
    t->hasAcceptableData = FALSE;
    t->entered = FALSE;
    return S_OK;
}

static HRESULT STDMETHODCALLTYPE NDT_Drop(
    IDropTarget *self, IDataObject *pDataObj, DWORD grfKeyState, POINTL pt, DWORD *pdwEffect)
{
    NucleusDropTarget *t = (NucleusDropTarget *)self;
    clear_preview(t);
    BOOL attached = FALSE;
    JNIEnv *env = attach_thread(&attached);
    if (!env) {
        *pdwEffect = DROPEFFECT_NONE;
        t->hasAcceptableData = FALSE;
        return S_OK;
    }

    NucleusDropData data = { 0 };
    extract_data(env, pDataObj, &data);
    jint x, y;
    to_client(t->hwnd, pt, &x, &y);

    if (!t->entered && data_is_acceptable(pDataObj)) {
        dispatch_data(env, t, &data);
        dispatch_enter(env, t, x, y, grfKeyState);
    }

    jint effect = DROPEFFECT_NONE_LOCAL;
    if (g_method_on_drop) {
        effect = (*env)->CallIntMethod(
            env, t->callbackRef, g_method_on_drop,
            (jlong)(intptr_t)t->hwnd, x, y, (jint)grfKeyState,
            data.files, data.text, data.uris);
        if (nucleus_jni_clear_exception(env)) {
            effect = DROPEFFECT_NONE_LOCAL;
        }
    }
    delete_local_data(env, &data);

    dispatch_data(env, t, NULL);
    detach_if_needed(attached);
    t->entered = FALSE;
    t->hasAcceptableData = FALSE;
    *pdwEffect = (effect == DROPEFFECT_COPY_LOCAL) ? DROPEFFECT_COPY : DROPEFFECT_NONE;
    return S_OK;
}

/* Static vtable shared by every NucleusDropTarget instance. */
static IDropTargetVtbl g_drop_target_vtbl = {
    NDT_QueryInterface,
    NDT_AddRef,
    NDT_Release,
    NDT_DragEnter,
    NDT_DragOver,
    NDT_DragLeave,
    NDT_Drop,
};

/* ---------------------------------------------------------------------- */
/* JNI exports                                                             */
/* ---------------------------------------------------------------------- */

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_8;
}

/* Resolves the Kotlin callback class & method IDs. Idempotent. */
static BOOL ensure_callback_methods(JNIEnv *env, jobject callback) {
    if (g_callback_class && g_method_on_data && g_method_on_enter && g_method_on_over &&
        g_method_on_leave && g_method_on_drop) return TRUE;

    jclass local = (*env)->GetObjectClass(env, callback);
    if (!local) return FALSE;
    g_callback_class = (jclass)(*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    if (!g_callback_class) return FALSE;

    g_method_on_enter = (*env)->GetMethodID(env, g_callback_class, "onDragEnter", "(JIIIZ)I");
    g_method_on_data  = (*env)->GetMethodID(env, g_callback_class, "onDragData",
        "(J[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;)V");
    g_method_on_over  = (*env)->GetMethodID(env, g_callback_class, "onDragOver",  "(JIIIZ)I");
    g_method_on_leave = (*env)->GetMethodID(env, g_callback_class, "onDragLeave", "(J)V");
    g_method_on_drop  = (*env)->GetMethodID(env, g_callback_class, "onDrop",
        "(JIII[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;)I");

    return g_method_on_data && g_method_on_enter && g_method_on_over && g_method_on_leave && g_method_on_drop;
}

/*
 * nativeRegister(hwnd, callback): allocates a NucleusDropTarget, calls
 * OleInitialize on the calling thread (= Tao event-loop thread), then
 * RegisterDragDrop. Returns 0 on success, negative on failure.
 */
JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoWindowsDndBridge_nativeRegister(
    JNIEnv *env, jclass cls, jlong hwnd, jobject callback)
{
    (void)cls;
    if (!hwnd || !callback) return -1;
    if (!ensure_callback_methods(env, callback)) return -2;
    ensure_formats();

    HRESULT hr = OleInitialize(NULL);
    /* OleInitialize returns S_FALSE if already initialized — both are OK. */
    if (FAILED(hr)) return -3;

    NucleusDropTarget *t = (NucleusDropTarget *)HeapAlloc(
        GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(NucleusDropTarget));
    if (!t) { OleUninitialize(); return -4; }

    t->lpVtbl = &g_drop_target_vtbl;
    t->refCount = 1;
    t->hwnd = (HWND)(intptr_t)hwnd;
    t->callbackRef = (*env)->NewGlobalRef(env, callback);
    if (!t->callbackRef) {
        HeapFree(GetProcessHeap(), 0, t);
        OleUninitialize();
        return -5;
    }

    /* Tao 0.35 unconditionally calls RegisterDragDrop on every window so it
     * can emit its own WindowEvent::FileDropped. Win32 only allows one
     * IDropTarget per HWND, so revoke whatever is currently bound before
     * registering ours. RevokeDragDrop fails harmlessly if nothing is bound. */
    RevokeDragDrop(t->hwnd);

    hr = RegisterDragDrop(t->hwnd, (IDropTarget *)t);
    if (FAILED(hr)) {
        IDropTarget_Release((IDropTarget *)t);
        OleUninitialize();
        /* Return the raw HRESULT so the caller can diagnose. */
        return (jint)hr;
    }

    /* RegisterDragDrop holds its own AddRef on the target; release the one
     * the caller (us) had. The COM target survives until RevokeDragDrop. */
    IDropTarget_Release((IDropTarget *)t);
    return 0;
}

/*
 * nativeRevoke(hwnd): RevokeDragDrop + OleUninitialize. Pairs 1:1 with
 * nativeRegister calls.
 */
JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoWindowsDndBridge_nativeRevoke(
    JNIEnv *env, jclass cls, jlong hwnd)
{
    (void)env; (void)cls;
    if (!hwnd) return -1;
    HRESULT hr = RevokeDragDrop((HWND)(intptr_t)hwnd);
    OleUninitialize();
    return SUCCEEDED(hr) ? 0 : -2;
}

/* ====================================================================== */
/* Outbound DnD — DoDragDrop session driven from Compose                   */
/* ====================================================================== */

/* ---- Helpers: build HGLOBAL payloads -------------------------------- */

/* Builds a CF_HDROP HGLOBAL from a list of WCHAR paths. The destination
 * receiving CF_HDROP via STGMEDIUM (TYMED_HGLOBAL) takes ownership of the
 * HGLOBAL and frees it via ReleaseStgMedium. We must therefore allocate a
 * fresh one for every GetData call. */
static HGLOBAL build_hdrop(JNIEnv *env, jobjectArray files) {
    if (!files) return NULL;
    jsize n = (*env)->GetArrayLength(env, files);
    if (n <= 0) return NULL;

    /* First pass: total WCHAR count incl. per-string null + final extra null. */
    SIZE_T total_wchars = 0;
    for (jsize i = 0; i < n; ++i) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, files, i);
        if (!s) continue;
        jsize len = (*env)->GetStringLength(env, s);
        total_wchars += (SIZE_T)len + 1; /* +1 for null terminator */
        (*env)->DeleteLocalRef(env, s);
    }
    total_wchars += 1; /* final extra null = double-null termination */

    SIZE_T cb = sizeof(DROPFILES) + total_wchars * sizeof(WCHAR);
    HGLOBAL hg = GlobalAlloc(GMEM_MOVEABLE | GMEM_ZEROINIT, cb);
    if (!hg) return NULL;

    DROPFILES *df = (DROPFILES *)GlobalLock(hg);
    if (!df) { GlobalFree(hg); return NULL; }
    df->pFiles = sizeof(DROPFILES);
    df->fWide = TRUE;

    WCHAR *cursor = (WCHAR *)((BYTE *)df + sizeof(DROPFILES));
    for (jsize i = 0; i < n; ++i) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, files, i);
        if (!s) continue;
        jsize len = (*env)->GetStringLength(env, s);
        const jchar *src = (*env)->GetStringChars(env, s, NULL);
        if (src) {
            for (jsize k = 0; k < len; ++k) cursor[k] = (WCHAR)src[k];
            (*env)->ReleaseStringChars(env, s, src);
            cursor[len] = L'\0';
            cursor += len + 1;
        }
        (*env)->DeleteLocalRef(env, s);
    }
    *cursor = L'\0';

    GlobalUnlock(hg);
    return hg;
}

/* Builds a CF_UNICODETEXT HGLOBAL from a Java string. */
static HGLOBAL build_unicode_text(JNIEnv *env, jstring text) {
    if (!text) return NULL;
    jsize len = (*env)->GetStringLength(env, text);
    SIZE_T cb = ((SIZE_T)len + 1) * sizeof(WCHAR);
    HGLOBAL hg = GlobalAlloc(GMEM_MOVEABLE | GMEM_ZEROINIT, cb);
    if (!hg) return NULL;

    WCHAR *p = (WCHAR *)GlobalLock(hg);
    if (!p) { GlobalFree(hg); return NULL; }
    const jchar *src = (*env)->GetStringChars(env, text, NULL);
    if (src) {
        for (jsize k = 0; k < len; ++k) p[k] = (WCHAR)src[k];
        (*env)->ReleaseStringChars(env, text, src);
    }
    p[len] = L'\0';
    GlobalUnlock(hg);
    return hg;
}

/* ---- IEnumFORMATETC ------------------------------------------------- */

typedef struct NucleusEnumFormatEtc {
    IEnumFORMATETCVtbl *lpVtbl;
    LONG     refCount;
    UINT     count;
    UINT     cursor;
    FORMATETC formats[3]; /* CF_HDROP, CF_UNICODETEXT, … */
} NucleusEnumFormatEtc;

static HRESULT STDMETHODCALLTYPE NEF_QueryInterface(IEnumFORMATETC *self, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IEnumFORMATETC)) {
        *ppv = self; IEnumFORMATETC_AddRef(self); return S_OK;
    }
    *ppv = NULL; return E_NOINTERFACE;
}
static ULONG STDMETHODCALLTYPE NEF_AddRef(IEnumFORMATETC *self) {
    return (ULONG)InterlockedIncrement(&((NucleusEnumFormatEtc *)self)->refCount);
}
static ULONG STDMETHODCALLTYPE NEF_Release(IEnumFORMATETC *self) {
    NucleusEnumFormatEtc *e = (NucleusEnumFormatEtc *)self;
    LONG n = InterlockedDecrement(&e->refCount);
    if (n == 0) HeapFree(GetProcessHeap(), 0, e);
    return (ULONG)n;
}
static HRESULT STDMETHODCALLTYPE NEF_Next(IEnumFORMATETC *self, ULONG celt, FORMATETC *rgelt, ULONG *pceltFetched) {
    NucleusEnumFormatEtc *e = (NucleusEnumFormatEtc *)self;
    ULONG fetched = 0;
    while (fetched < celt && e->cursor < e->count) {
        rgelt[fetched] = e->formats[e->cursor];
        e->cursor++; fetched++;
    }
    if (pceltFetched) *pceltFetched = fetched;
    return (fetched == celt) ? S_OK : S_FALSE;
}
static HRESULT STDMETHODCALLTYPE NEF_Skip(IEnumFORMATETC *self, ULONG celt) {
    NucleusEnumFormatEtc *e = (NucleusEnumFormatEtc *)self;
    if (e->cursor + celt > e->count) { e->cursor = e->count; return S_FALSE; }
    e->cursor += celt; return S_OK;
}
static HRESULT STDMETHODCALLTYPE NEF_Reset(IEnumFORMATETC *self) {
    ((NucleusEnumFormatEtc *)self)->cursor = 0; return S_OK;
}
static HRESULT STDMETHODCALLTYPE NEF_Clone(IEnumFORMATETC *self, IEnumFORMATETC **ppenum) { (void)self; (void)ppenum; return E_NOTIMPL; }

static IEnumFORMATETCVtbl g_enum_vtbl = {
    NEF_QueryInterface, NEF_AddRef, NEF_Release,
    NEF_Next, NEF_Skip, NEF_Reset, NEF_Clone,
};

static IEnumFORMATETC *make_enum(const FORMATETC *src, UINT count) {
    NucleusEnumFormatEtc *e = (NucleusEnumFormatEtc *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(NucleusEnumFormatEtc));
    if (!e) return NULL;
    e->lpVtbl = &g_enum_vtbl;
    e->refCount = 1;
    e->count = count;
    for (UINT i = 0; i < count && i < 3; ++i) e->formats[i] = src[i];
    return (IEnumFORMATETC *)e;
}

/* ---- IDataObject ---------------------------------------------------- */

typedef struct NucleusDataObject {
    IDataObjectVtbl *lpVtbl;
    LONG     refCount;
    JavaVM  *vm;
    /* Pre-baked source data, materialized once at session start.
     * GetData clones from these into fresh HGLOBALs as the destination
     * takes ownership via ReleaseStgMedium. */
    HGLOBAL  src_hdrop;        /* may be NULL */
    HGLOBAL  src_text;         /* may be NULL */
    UINT     n_formats;
    FORMATETC formats[2];
} NucleusDataObject;

static HGLOBAL clone_hglobal(HGLOBAL src) {
    if (!src) return NULL;
    SIZE_T cb = GlobalSize(src);
    HGLOBAL dst = GlobalAlloc(GMEM_MOVEABLE, cb);
    if (!dst) return NULL;
    void *psrc = GlobalLock(src);
    void *pdst = GlobalLock(dst);
    if (psrc && pdst) memcpy(pdst, psrc, cb);
    if (psrc) GlobalUnlock(src);
    if (pdst) GlobalUnlock(dst);
    return dst;
}

static HRESULT STDMETHODCALLTYPE NDO_QueryInterface(IDataObject *self, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IDataObject)) {
        *ppv = self; IDataObject_AddRef(self); return S_OK;
    }
    *ppv = NULL; return E_NOINTERFACE;
}
static ULONG STDMETHODCALLTYPE NDO_AddRef(IDataObject *self) {
    return (ULONG)InterlockedIncrement(&((NucleusDataObject *)self)->refCount);
}
static ULONG STDMETHODCALLTYPE NDO_Release(IDataObject *self) {
    NucleusDataObject *o = (NucleusDataObject *)self;
    LONG n = InterlockedDecrement(&o->refCount);
    if (n == 0) {
        if (o->src_hdrop) GlobalFree(o->src_hdrop);
        if (o->src_text)  GlobalFree(o->src_text);
        HeapFree(GetProcessHeap(), 0, o);
    }
    return (ULONG)n;
}
static HRESULT STDMETHODCALLTYPE NDO_GetData(IDataObject *self, FORMATETC *pfe, STGMEDIUM *psm) {
    NucleusDataObject *o = (NucleusDataObject *)self;
    if (!pfe || !psm) return E_INVALIDARG;
    if (!(pfe->tymed & TYMED_HGLOBAL)) return DV_E_TYMED;
    if (pfe->dwAspect != DVASPECT_CONTENT) return DV_E_DVASPECT;

    HGLOBAL src = NULL;
    if (pfe->cfFormat == CF_HDROP) src = o->src_hdrop;
    else if (pfe->cfFormat == CF_UNICODETEXT) src = o->src_text;
    else return DV_E_FORMATETC;
    if (!src) return DV_E_FORMATETC;

    HGLOBAL clone = clone_hglobal(src);
    if (!clone) return E_OUTOFMEMORY;

    psm->tymed = TYMED_HGLOBAL;
    psm->hGlobal = clone;
    psm->pUnkForRelease = NULL;
    return S_OK;
}
static HRESULT STDMETHODCALLTYPE NDO_GetDataHere(IDataObject *self, FORMATETC *pfe, STGMEDIUM *psm) {
    (void)self; (void)pfe; (void)psm; return E_NOTIMPL;
}
static HRESULT STDMETHODCALLTYPE NDO_QueryGetData(IDataObject *self, FORMATETC *pfe) {
    NucleusDataObject *o = (NucleusDataObject *)self;
    if (!pfe) return E_INVALIDARG;
    if (!(pfe->tymed & TYMED_HGLOBAL)) return DV_E_TYMED;
    if (pfe->dwAspect != DVASPECT_CONTENT) return DV_E_DVASPECT;
    if (pfe->cfFormat == CF_HDROP && o->src_hdrop) return S_OK;
    if (pfe->cfFormat == CF_UNICODETEXT && o->src_text) return S_OK;
    return DV_E_FORMATETC;
}
static HRESULT STDMETHODCALLTYPE NDO_GetCanonicalFormatEtc(IDataObject *self, FORMATETC *in, FORMATETC *out) {
    (void)self;
    if (in && out) { *out = *in; out->ptd = NULL; }
    return DATA_S_SAMEFORMATETC;
}
static HRESULT STDMETHODCALLTYPE NDO_SetData(IDataObject *self, FORMATETC *pfe, STGMEDIUM *psm, BOOL fRelease) {
    (void)self; (void)pfe; (void)psm; (void)fRelease; return E_NOTIMPL;
}
static HRESULT STDMETHODCALLTYPE NDO_EnumFormatEtc(IDataObject *self, DWORD direction, IEnumFORMATETC **ppenum) {
    NucleusDataObject *o = (NucleusDataObject *)self;
    if (!ppenum) return E_POINTER;
    if (direction != DATADIR_GET) { *ppenum = NULL; return E_NOTIMPL; }
    *ppenum = make_enum(o->formats, o->n_formats);
    return *ppenum ? S_OK : E_OUTOFMEMORY;
}
static HRESULT STDMETHODCALLTYPE NDO_DAdvise(IDataObject *self, FORMATETC *pfe, DWORD a, IAdviseSink *s, DWORD *p) {
    (void)self;(void)pfe;(void)a;(void)s;(void)p; return OLE_E_ADVISENOTSUPPORTED;
}
static HRESULT STDMETHODCALLTYPE NDO_DUnadvise(IDataObject *self, DWORD c) { (void)self;(void)c; return OLE_E_ADVISENOTSUPPORTED; }
static HRESULT STDMETHODCALLTYPE NDO_EnumDAdvise(IDataObject *self, IEnumSTATDATA **p) { (void)self;(void)p; return OLE_E_ADVISENOTSUPPORTED; }

static IDataObjectVtbl g_data_object_vtbl = {
    NDO_QueryInterface, NDO_AddRef, NDO_Release,
    NDO_GetData, NDO_GetDataHere, NDO_QueryGetData,
    NDO_GetCanonicalFormatEtc, NDO_SetData, NDO_EnumFormatEtc,
    NDO_DAdvise, NDO_DUnadvise, NDO_EnumDAdvise,
};

/* ---- IDropSource ---------------------------------------------------- */

typedef struct NucleusDropSource {
    IDropSourceVtbl *lpVtbl;
    LONG refCount;
    jobject   pumpRef;    /* GlobalRef on the Kotlin DragPump, or NULL */
    jmethodID pumpMethod; /* DragPump.pump()V */
} NucleusDropSource;

/*
 * Lets the host breathe while DoDragDrop owns the thread.
 *
 * DoDragDrop pumps its own Win32 modal loop for the whole drag, so the Tao
 * event loop — which is also the Compose dispatcher and the render thread —
 * stops iterating: no MainEventsCleared, no dispatcher drain, no frame. The
 * window would sit frozen until the user drops.
 *
 * Windows calls QueryContinueDrag on every mouse/keyboard state change during
 * the drag, which is exactly the hook Qt uses for the same problem
 * (QWindowsOleDropSource::QueryContinueDrag → QGuiApplication::processEvents).
 * We mirror that: each callback upcalls into Kotlin, which drains the main
 * dispatcher and paints one frame.
 *
 * Consequence to be aware of: with the cursor held still Windows stops calling
 * us, so a running animation stalls until the next movement. Same trade-off Qt
 * ships with, and far better than freezing outright.
 */
static void pump_host(NucleusDropSource *s) {
    if (!s->pumpRef || !s->pumpMethod) return;
    BOOL attached = FALSE;
    JNIEnv *env = attach_thread(&attached);
    if (!env) return;
    (*env)->CallVoidMethod(env, s->pumpRef, s->pumpMethod);
    if (nucleus_jni_clear_exception(env)) {
        /* Must not leave a pending exception across the COM return: the OLE
         * drag loop calls straight back into us and JNI would abort. */
        /* Whatever broke (GL context, Skia recording) will break again on the
         * very next mouse-move, and we are called once per move — latch the
         * pump off so one failure reports once instead of flooding logs with
         * thousands of traces. The drag degrades to the old frozen-but-quiet
         * behaviour and still completes normally. */
        s->pumpMethod = NULL;
    }
    detach_if_needed(attached);
}

static HRESULT STDMETHODCALLTYPE NDS_QueryInterface(IDropSource *self, REFIID riid, void **ppv) {
    if (!ppv) return E_POINTER;
    if (IsEqualIID(riid, &IID_IUnknown) || IsEqualIID(riid, &IID_IDropSource)) {
        *ppv = self; IDropSource_AddRef(self); return S_OK;
    }
    *ppv = NULL; return E_NOINTERFACE;
}
static ULONG STDMETHODCALLTYPE NDS_AddRef(IDropSource *self) {
    return (ULONG)InterlockedIncrement(&((NucleusDropSource *)self)->refCount);
}
static ULONG STDMETHODCALLTYPE NDS_Release(IDropSource *self) {
    NucleusDropSource *s = (NucleusDropSource *)self;
    LONG n = InterlockedDecrement(&s->refCount);
    if (n == 0) {
        if (s->pumpRef && g_vm) {
            BOOL attached = FALSE;
            JNIEnv *env = attach_thread(&attached);
            if (env) (*env)->DeleteGlobalRef(env, s->pumpRef);
            detach_if_needed(attached);
        }
        HeapFree(GetProcessHeap(), 0, s);
    }
    return (ULONG)n;
}
static HRESULT STDMETHODCALLTYPE NDS_QueryContinueDrag(IDropSource *self, BOOL fEscape, DWORD grfKeyState) {
    if (fEscape) return DRAGDROP_S_CANCEL;
    /* Drop on left-button release. MK_LBUTTON is bit 0x01 in grfKeyState. */
    if (!(grfKeyState & MK_LBUTTON)) return DRAGDROP_S_DROP;
    /* Still dragging: give the frozen host a slice before returning to the
     * modal loop. Deliberately not done on the cancel/drop paths above —
     * DoDragDrop is about to return and the normal loop resumes anyway. */
    pump_host((NucleusDropSource *)self);
    return S_OK;
}
static HRESULT STDMETHODCALLTYPE NDS_GiveFeedback(IDropSource *self, DWORD dwEffect) {
    (void)self; (void)dwEffect;
    /* Use OS-default cursors. */
    return DRAGDROP_S_USEDEFAULTCURSORS;
}

static IDropSourceVtbl g_drop_source_vtbl = {
    NDS_QueryInterface, NDS_AddRef, NDS_Release,
    NDS_QueryContinueDrag, NDS_GiveFeedback,
};

/* ---- nativeStartDrag JNI export ------------------------------------- */

JNIEXPORT jint JNICALL
Java_dev_nucleusframework_window_tao_ffi_NativeTaoWindowsDndBridge_nativeStartDrag(
    JNIEnv *env, jclass cls, jlong hwnd, jobjectArray files, jstring text, jint allowedEffects,
    jobject pump)
{
    (void)cls; (void)hwnd;

    /* Materialize source data once. */
    HGLOBAL hdrop = build_hdrop(env, files);
    HGLOBAL htext = build_unicode_text(env, text);
    if (!hdrop && !htext) return 0; /* DROPEFFECT_NONE — nothing to drag */

    /* Allocate IDataObject. */
    NucleusDataObject *obj = (NucleusDataObject *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(NucleusDataObject));
    if (!obj) {
        if (hdrop) GlobalFree(hdrop);
        if (htext) GlobalFree(htext);
        return 0;
    }
    obj->lpVtbl = &g_data_object_vtbl;
    obj->refCount = 1;
    obj->vm = g_vm;
    obj->src_hdrop = hdrop;
    obj->src_text = htext;

    UINT idx = 0;
    if (hdrop) {
        obj->formats[idx].cfFormat = CF_HDROP;
        obj->formats[idx].ptd = NULL;
        obj->formats[idx].dwAspect = DVASPECT_CONTENT;
        obj->formats[idx].lindex = -1;
        obj->formats[idx].tymed = TYMED_HGLOBAL;
        idx++;
    }
    if (htext) {
        obj->formats[idx].cfFormat = CF_UNICODETEXT;
        obj->formats[idx].ptd = NULL;
        obj->formats[idx].dwAspect = DVASPECT_CONTENT;
        obj->formats[idx].lindex = -1;
        obj->formats[idx].tymed = TYMED_HGLOBAL;
        idx++;
    }
    obj->n_formats = idx;

    /* Allocate IDropSource. */
    NucleusDropSource *src = (NucleusDropSource *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(NucleusDropSource));
    if (!src) {
        IDataObject_Release((IDataObject *)obj);
        return 0;
    }
    src->lpVtbl = &g_drop_source_vtbl;
    src->refCount = 1;

    /* Resolve the pump upcall. Optional: a failure here only costs the
     * host its frames during the drag, so keep the session going. */
    if (pump) {
        jclass pumpClass = (*env)->GetObjectClass(env, pump);
        if (pumpClass) {
            src->pumpMethod = (*env)->GetMethodID(env, pumpClass, "pump", "()V");
            (*env)->DeleteLocalRef(env, pumpClass);
        }
        if (src->pumpMethod) {
            src->pumpRef = (*env)->NewGlobalRef(env, pump);
            if (!src->pumpRef) src->pumpMethod = NULL;
        }
        nucleus_jni_clear_exception(env);
    }

    /* DoDragDrop pumps its own modal loop until the user releases or escapes.
     * The thread must be STA — guaranteed if nativeRegister was called earlier
     * (which OleInitializes), but call it defensively here in case outbound
     * drag is the very first DnD operation. */
    HRESULT ole_hr = OleInitialize(NULL);
    DWORD result_effect = DROPEFFECT_NONE;
    HRESULT hr = DoDragDrop(
        (IDataObject *)obj,
        (IDropSource *)src,
        (DWORD)allowedEffects,
        &result_effect);

    IDropSource_Release((IDropSource *)src);
    IDataObject_Release((IDataObject *)obj);
    if (SUCCEEDED(ole_hr)) OleUninitialize();

    if (hr == DRAGDROP_S_DROP) {
        /* Map DROPEFFECT_* to our public bitmask values. */
        if (result_effect & DROPEFFECT_COPY) return 1;
        if (result_effect & DROPEFFECT_MOVE) return 2;
        if (result_effect & DROPEFFECT_LINK) return 4;
        return 0;
    }
    return 0;
}
