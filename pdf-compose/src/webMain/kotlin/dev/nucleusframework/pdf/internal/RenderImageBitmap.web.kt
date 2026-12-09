@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.pdf.internal

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import dev.nucleusframework.pdf.InternalNucleusPdfApi
import dev.nucleusframework.pdf.PdfDocument
import dev.nucleusframework.pdf.RenderQuality
import dev.nucleusframework.pdf.copyIntoSkiko
import dev.nucleusframework.pdf.renderPageBuffer
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ImageInfo
import kotlin.js.ExperimentalWasmJsInterop

@OptIn(InternalNucleusPdfApi::class)
internal actual suspend fun PdfDocument.renderImageBitmap(
    pageIndex: Int,
    widthPx: Int,
    heightPx: Int,
    quality: RenderQuality,
): ImageBitmap? {
    val pixels = renderPageBuffer(pageIndex, widthPx, heightPx, quality) ?: return null
    // pdfium writes BGRA, matching Skia's native N32 colour type on wasm — no swizzle. The
    // worker's buffer goes straight into the bitmap's own pixels: one copy, the one between the
    // worker's heap and Skia's (a Data + Image + Bitmap.makeFromImage took a second).
    val bitmap = Bitmap()
    if (!bitmap.allocPixels(ImageInfo.makeN32(widthPx, heightPx, ColorAlphaType.PREMUL))) {
        bitmap.close()
        return null
    }
    val pixmap = bitmap.peekPixels()
    if (pixmap == null || pixmap.rowBytes != widthPx * BYTES_PER_PIXEL) {
        // Skia pads no row of a bitmap it allocates itself; a padded one is not worth a path.
        pixmap?.close()
        bitmap.close()
        return null
    }
    pixels.copyIntoSkiko(pixmap.addr)
    pixmap.close()
    bitmap.notifyPixelsChanged()
    bitmap.setImmutable()
    return bitmap.asComposeImageBitmap()
}

private const val BYTES_PER_PIXEL = 4
