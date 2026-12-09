/*
 * The hand-written half of libnucleus_pdfium: JNI_OnLoad and the native memory PdfiumMemory
 * reads and writes on JVM and Android. Every PDFium function has its own forwarder in
 * pdfium_jni_generated.c (pdfium/generator/generate.py).
 *
 * Pointers cross as jlong. Copies go through Get/SetByteArrayRegion, which copy straight
 * between the Java array and native memory.
 */
#include <jni.h>
#include "../jni/nucleus_pdfium_jni.h"
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#if defined(_WIN32)
#include <windows.h>

/*
 * pdfium.dll ships next to nucleus_pdfium.dll, but Windows never looks for a dependency in the
 * directory of the DLL that needs it. nucleus_pdfium.dll is linked with /DELAYLOAD:pdfium.dll,
 * and this loads it from our own directory before the first call: the delay-load helper then
 * finds the module already in the process by its name.
 */
static void preloadPdfium(void) {
    HMODULE self = NULL;
    if (!GetModuleHandleExW(
            GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
            (LPCWSTR)(void*)&preloadPdfium, &self)) {
        return;
    }
    wchar_t path[MAX_PATH + 16];
    DWORD length = GetModuleFileNameW(self, path, MAX_PATH);
    if (length == 0 || length >= MAX_PATH) return;
    while (length > 0 && path[length - 1] != L'\\' && path[length - 1] != L'/') length--;
    const wchar_t* name = L"pdfium.dll";
    for (int i = 0; name[i] != 0; i++) path[length++] = name[i];
    path[length] = 0;
    LoadLibraryExW(path, NULL, LOAD_WITH_ALTERED_SEARCH_PATH);
}
#endif

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void)vm;
    (void)reserved;
#if defined(_WIN32)
    preloadPdfium();
#endif
    return JNI_VERSION_1_6;
}

#define PTR(value) ((void*)(intptr_t)(value))
#define MEMORY(name) JNICALL Java_dev_nucleusframework_pdfium_PdfiumMemory_##name

JNIEXPORT jlong MEMORY(nAlloc)(JNIEnv* env, jclass cls, jint size) {
    (void)env;
    (void)cls;
    return size <= 0 ? 0 : (jlong)(intptr_t)calloc(1, (size_t)size);
}

JNIEXPORT void MEMORY(nFree)(JNIEnv* env, jclass cls, jlong ptr) {
    (void)env;
    (void)cls;
    free(PTR(ptr));
}

JNIEXPORT void MEMORY(nRead)(JNIEnv* env, jclass cls, jlong ptr, jbyteArray dst, jint offset, jint length) {
    (void)cls;
    (*env)->SetByteArrayRegion(env, dst, offset, length, (const jbyte*)PTR(ptr));
}

JNIEXPORT void MEMORY(nWrite)(JNIEnv* env, jclass cls, jlong ptr, jbyteArray src, jint offset, jint length) {
    (void)cls;
    (*env)->GetByteArrayRegion(env, src, offset, length, (jbyte*)PTR(ptr));
}

JNIEXPORT jint MEMORY(nGetInt)(JNIEnv* env, jclass cls, jlong ptr) {
    (void)env;
    (void)cls;
    int32_t value;
    memcpy(&value, PTR(ptr), sizeof(value));
    return value;
}

JNIEXPORT void MEMORY(nSetInt)(JNIEnv* env, jclass cls, jlong ptr, jint value) {
    (void)env;
    (void)cls;
    int32_t v = value;
    memcpy(PTR(ptr), &v, sizeof(v));
}

JNIEXPORT jfloat MEMORY(nGetFloat)(JNIEnv* env, jclass cls, jlong ptr) {
    (void)env;
    (void)cls;
    float value;
    memcpy(&value, PTR(ptr), sizeof(value));
    return value;
}

JNIEXPORT jdouble MEMORY(nGetDouble)(JNIEnv* env, jclass cls, jlong ptr) {
    (void)env;
    (void)cls;
    double value;
    memcpy(&value, PTR(ptr), sizeof(value));
    return value;
}

JNIEXPORT jlong MEMORY(nGetPointer)(JNIEnv* env, jclass cls, jlong ptr) {
    (void)env;
    (void)cls;
    void* value;
    memcpy(&value, PTR(ptr), sizeof(value));
    return (jlong)(intptr_t)value;
}

JNIEXPORT jint MEMORY(nPointerSize)(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    return (jint)sizeof(void*);
}

JNIEXPORT void MEMORY(nFill)(JNIEnv* env, jclass cls, jlong ptr, jint value, jint length) {
    (void)env;
    (void)cls;
    memset(PTR(ptr), value, (size_t)length);
}

JNIEXPORT jint MEMORY(nCLongSize)(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    return (jint)sizeof(unsigned long);
}

/* Typed loads and stores, through memcpy: struct fields need not be aligned for the JVM type. */
#define ACCESSORS(jtype, ctype, get, set)                                                \
    JNIEXPORT jtype MEMORY(get)(JNIEnv* env, jclass cls, jlong ptr) {                    \
        (void)env;                                                                       \
        (void)cls;                                                                       \
        ctype value;                                                                     \
        memcpy(&value, PTR(ptr), sizeof(value));                                         \
        return (jtype)value;                                                             \
    }                                                                                    \
    JNIEXPORT void MEMORY(set)(JNIEnv* env, jclass cls, jlong ptr, jtype value) {        \
        (void)env;                                                                       \
        (void)cls;                                                                       \
        ctype v = (ctype)value;                                                          \
        memcpy(PTR(ptr), &v, sizeof(v));                                                 \
    }

ACCESSORS(jbyte, int8_t, nGetByte, nSetByte)
ACCESSORS(jshort, int16_t, nGetShort, nSetShort)
ACCESSORS(jlong, int64_t, nGetLong, nSetLong)

JNIEXPORT void MEMORY(nSetFloat)(JNIEnv* env, jclass cls, jlong ptr, jfloat value) {
    (void)env;
    (void)cls;
    float v = value;
    memcpy(PTR(ptr), &v, sizeof(v));
}

JNIEXPORT void MEMORY(nSetDouble)(JNIEnv* env, jclass cls, jlong ptr, jdouble value) {
    (void)env;
    (void)cls;
    double v = value;
    memcpy(PTR(ptr), &v, sizeof(v));
}
