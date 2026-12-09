package dev.nucleusframework.pdf.internal

import androidx.compose.ui.graphics.ImageBitmap
import dev.nucleusframework.pdf.InternalNucleusPdfApi
import dev.nucleusframework.pdf.PdfDocument
import dev.nucleusframework.pdf.RenderQuality
import dev.nucleusframework.pdf.renderPageInto

/**
 * Allocates a [width] × [height] bitmap, lets [render] write its pixels in place (pointer, row
 * stride in bytes, whether the memory is R,G,B,A rather than B,G,R,A) and returns it, or fails
 * when [render] returns false. Skia on JVM and iOS, android.graphics.Bitmap on Android.
 */
internal expect fun renderImageBitmap(
    width: Int,
    height: Int,
    render: (pixels: Long, stride: Int, rgba: Boolean) -> Boolean,
): ImageBitmap

@OptIn(InternalNucleusPdfApi::class)
internal actual suspend fun PdfDocument.renderImageBitmap(
    pageIndex: Int,
    widthPx: Int,
    heightPx: Int,
    quality: RenderQuality,
): ImageBitmap? {
    if (widthPx <= 0 || heightPx <= 0) return null
    return renderPageInto(pageIndex, widthPx, heightPx, quality) { draw ->
        try {
            renderImageBitmap(widthPx, heightPx, draw)
        } catch (_: IllegalStateException) {
            null // The bitmap could not be allocated, or PDFium refused it.
        } catch (_: OutOfMemoryError) {
            null
        }
    }
}
