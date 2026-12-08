@file:JvmName("AndroidBitmaps")

package dev.nucleusframework.pdf.internal

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

/** `AndroidBitmap_lockPixels`: the pixel address of [bitmap], or 0 (nucleus_pdf_android.c). */
private external fun lockPixels(bitmap: Bitmap): Long

/** `AndroidBitmap_unlockPixels`. */
private external fun unlockPixels(bitmap: Bitmap)

// ARGB_8888 is laid out R,G,B,A in memory: PDFium is asked for that byte order.
internal actual fun renderImageBitmap(
    width: Int,
    height: Int,
    render: (pixels: Long, stride: Int, rgba: Boolean) -> Boolean,
): ImageBitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val pixels = lockPixels(bitmap)
    check(pixels != 0L) { "Could not lock the bitmap's pixels" }
    val rendered =
        try {
            render(pixels, bitmap.rowBytes, true)
        } finally {
            unlockPixels(bitmap)
        }
    check(rendered) { "PDFium could not render the page" }
    return bitmap.asImageBitmap()
}

/** `libnucleus_pdf.so` and `libpdfium.so` ship in the pdf-reader-android AAR. */
internal actual object PdfiumLibrary {
    private val loaded: Unit by lazy { System.loadLibrary("nucleus_pdf") }

    actual fun ensureLoaded() = loaded
}
