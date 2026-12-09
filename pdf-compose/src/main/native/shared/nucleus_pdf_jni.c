/*
 * JNI forwarders for NucleusPdf, shared by the desktop library and the Android .so.
 *
 * The Kotlin side declares each NucleusPdf_* function once, as an `external fun` in
 * src/pdfiumMain (PdfiumNative.kt): JVM and Android reach it through the forwarder below,
 * iOS links the C symbol directly through @SymbolName. Pointers cross as jlong, which is
 * why every forwarder is a plain cast and nothing here touches a Java object, apart from
 * the direct buffer the JNI copies go through.
 */
#include <jni.h>
#include <stdint.h>

#include "nucleus_pdf.h"

#if defined(_WIN32)
#include <windows.h>

/*
 * pdfium.dll ships next to nucleus_pdf.dll, but Windows never looks for a dependency in the
 * directory of the DLL that needs it. nucleus_pdf.dll is linked with /DELAYLOAD:pdfium.dll,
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
#if defined(_WIN32)
    preloadPdfium();
#endif
    return JNI_VERSION_1_6;
}

#define PTR(value) ((void*)(intptr_t)(value))
#define HANDLE(value) ((jlong)(intptr_t)(value))
#define FORWARD(name) JNICALL Java_dev_nucleusframework_pdf_internal_PdfiumNative_##name

JNIEXPORT jlong FORWARD(pdfiumAlloc)(JNIEnv* env, jclass cls, jint size) {
    return HANDLE(NucleusPdf_alloc(size));
}

JNIEXPORT void FORWARD(pdfiumFree)(JNIEnv* env, jclass cls, jlong ptr) {
    NucleusPdf_free(PTR(ptr));
}

JNIEXPORT jlong FORWARD(pdfiumOpenDocument)(JNIEnv* env, jclass cls, jlong data, jint size, jlong password, jlong outError) {
    return HANDLE(NucleusPdf_openDocument(PTR(data), size, (const char*)PTR(password), (int32_t*)PTR(outError)));
}

JNIEXPORT void FORWARD(pdfiumCloseDocument)(JNIEnv* env, jclass cls, jlong doc) {
    NucleusPdf_closeDocument(PTR(doc));
}

JNIEXPORT jint FORWARD(pdfiumPageCount)(JNIEnv* env, jclass cls, jlong doc) {
    return NucleusPdf_pageCount(PTR(doc));
}

JNIEXPORT jint FORWARD(pdfiumMetaText)(JNIEnv* env, jclass cls, jlong doc, jlong tag, jlong out, jint capacity) {
    return NucleusPdf_metaText(PTR(doc), (const char*)PTR(tag), (uint16_t*)PTR(out), capacity);
}

JNIEXPORT jlong FORWARD(pdfiumLoadPage)(JNIEnv* env, jclass cls, jlong doc, jint index) {
    return HANDLE(NucleusPdf_loadPage(PTR(doc), index));
}

JNIEXPORT void FORWARD(pdfiumClosePage)(JNIEnv* env, jclass cls, jlong page) {
    NucleusPdf_closePage(PTR(page));
}

JNIEXPORT jfloat FORWARD(pdfiumPageWidth)(JNIEnv* env, jclass cls, jlong page) {
    return NucleusPdf_pageWidth(PTR(page));
}

JNIEXPORT jfloat FORWARD(pdfiumPageHeight)(JNIEnv* env, jclass cls, jlong page) {
    return NucleusPdf_pageHeight(PTR(page));
}

JNIEXPORT jint FORWARD(pdfiumRenderPage)(
    JNIEnv* env, jclass cls, jlong page, jlong pixels, jint width, jint height, jint stride, jint flags) {
    return NucleusPdf_renderPage(PTR(page), PTR(pixels), width, height, stride, flags);
}

JNIEXPORT jint FORWARD(pdfiumCharCount)(JNIEnv* env, jclass cls, jlong page) {
    return NucleusPdf_charCount(PTR(page));
}

JNIEXPORT jint FORWARD(pdfiumPageText)(JNIEnv* env, jclass cls, jlong page, jlong out, jint capacity) {
    return NucleusPdf_pageText(PTR(page), (uint16_t*)PTR(out), capacity);
}

JNIEXPORT jint FORWARD(pdfiumCharBoxes)(JNIEnv* env, jclass cls, jlong page, jlong codepoints, jlong boxes, jint capacity) {
    return NucleusPdf_charBoxes(PTR(page), (int32_t*)PTR(codepoints), (float*)PTR(boxes), capacity);
}

JNIEXPORT jint FORWARD(pdfiumTextRectCount)(JNIEnv* env, jclass cls, jlong page) {
    return NucleusPdf_textRectCount(PTR(page));
}

JNIEXPORT jint FORWARD(pdfiumTextRect)(JNIEnv* env, jclass cls, jlong page, jint index, jlong box) {
    return NucleusPdf_textRect(PTR(page), index, (float*)PTR(box));
}

JNIEXPORT jint FORWARD(pdfiumTextRectText)(JNIEnv* env, jclass cls, jlong page, jint index, jlong out, jint capacity) {
    return NucleusPdf_textRectText(PTR(page), index, (uint16_t*)PTR(out), capacity);
}

JNIEXPORT jint FORWARD(pdfiumLinkCount)(JNIEnv* env, jclass cls, jlong page) {
    return NucleusPdf_linkCount(PTR(page));
}

JNIEXPORT jint FORWARD(pdfiumLink)(JNIEnv* env, jclass cls, jlong page, jint index, jlong box, jlong destPage, jlong isWeb) {
    return NucleusPdf_link(PTR(page), index, (float*)PTR(box), (int32_t*)PTR(destPage), (int32_t*)PTR(isWeb));
}

JNIEXPORT jint FORWARD(pdfiumLinkUri)(JNIEnv* env, jclass cls, jlong page, jint index, jlong out, jint capacity) {
    return NucleusPdf_linkUri(PTR(page), index, (uint16_t*)PTR(out), capacity);
}

/* A direct ByteBuffer over [size] bytes at [ptr], for the copies in and out of native memory. */
JNIEXPORT jobject JNICALL Java_dev_nucleusframework_pdf_internal_PdfiumJni_directBuffer(
    JNIEnv* env, jclass cls, jlong ptr, jint size) {
    return (*env)->NewDirectByteBuffer(env, PTR(ptr), (jlong)size);
}
