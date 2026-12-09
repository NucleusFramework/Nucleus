/*
 * Android-only JNI: the pixel memory of an android.graphics.Bitmap, which PDFium draws into
 * directly (AndroidBitmapPixels.kt in :pdfium). Built into libnucleus_pdfium.so with
 * ../pdfium/src/main/native/shared by this module.
 */
#include <android/bitmap.h>
#include <jni.h>
#include <stdint.h>

JNIEXPORT jlong JNICALL Java_dev_nucleusframework_pdfium_AndroidBitmapPixels_nLock(
    JNIEnv* env, jclass cls, jobject bitmap) {
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return 0;
    void* pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;
    return (jlong)(intptr_t)pixels;
}

JNIEXPORT void JNICALL Java_dev_nucleusframework_pdfium_AndroidBitmapPixels_nUnlock(
    JNIEnv* env, jclass cls, jobject bitmap) {
    AndroidBitmap_unlockPixels(env, bitmap);
}
