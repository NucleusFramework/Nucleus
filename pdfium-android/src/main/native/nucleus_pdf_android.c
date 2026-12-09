/*
 * Android-only JNI: the pixel memory of an android.graphics.Bitmap, which PDFium draws into
 * directly (Platform.android.kt). Built into libnucleus_pdf.so with ../pdf-compose/src/main/native/shared by this module.
 */
#include <android/bitmap.h>
#include <jni.h>
#include <stdint.h>

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_pdf_internal_AndroidBitmaps_lockPixels(
    JNIEnv* env, jclass cls, jobject bitmap) {
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return 0;
    void* pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;
    return (jlong)(intptr_t)pixels;
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_pdf_internal_AndroidBitmaps_unlockPixels(
    JNIEnv* env, jclass cls, jobject bitmap) {
    AndroidBitmap_unlockPixels(env, bitmap);
}
