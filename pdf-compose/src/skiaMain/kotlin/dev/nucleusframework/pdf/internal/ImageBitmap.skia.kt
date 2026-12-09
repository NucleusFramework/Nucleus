package dev.nucleusframework.pdf.internal

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Pixmap

// JVM + iOS: PDFium draws into the Skia bitmap's own pixel memory. B,G,R,A is spelled out
// rather than left to N32, whose byte order differs between platforms.

/** The address of [pixmap]'s first pixel. */
internal expect fun pixelAddress(pixmap: Pixmap): Long

internal actual fun renderImageBitmap(
    width: Int,
    height: Int,
    render: (pixels: Long, stride: Int, rgba: Boolean) -> Boolean,
): ImageBitmap {
    val bitmap = Bitmap()
    check(bitmap.allocPixels(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.PREMUL))) {
        "Could not allocate a $width x $height bitmap"
    }
    val pixmap = checkNotNull(bitmap.peekPixels()) { "The bitmap has no pixel memory" }
    check(render(pixelAddress(pixmap), pixmap.rowBytes, false)) { "PDFium could not render the page" }
    bitmap.notifyPixelsChanged()
    bitmap.setImmutable()
    return bitmap.asComposeImageBitmap()
}
