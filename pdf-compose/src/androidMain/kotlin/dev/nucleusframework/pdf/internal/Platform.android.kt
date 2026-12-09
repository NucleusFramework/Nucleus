@file:JvmName("AndroidBitmaps")

package dev.nucleusframework.pdf.internal

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.nucleusframework.pdfium.AndroidBitmapPixels

// ARGB_8888 is laid out R,G,B,A in memory: PDFium is asked for that byte order.
internal actual fun renderImageBitmap(
    width: Int,
    height: Int,
    render: (pixels: Long, stride: Int, rgba: Boolean) -> Boolean,
): ImageBitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val pixels = AndroidBitmapPixels.lock(bitmap)
    check(pixels != 0L) { "Could not lock the bitmap's pixels" }
    val rendered =
        try {
            render(pixels, bitmap.rowBytes, true)
        } finally {
            AndroidBitmapPixels.unlock(bitmap)
        }
    check(rendered) { "PDFium could not render the page" }
    return bitmap.asImageBitmap()
}
