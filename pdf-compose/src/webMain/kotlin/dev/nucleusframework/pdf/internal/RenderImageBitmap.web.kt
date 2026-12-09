@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.pdf.internal

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import dev.nucleusframework.pdf.InternalNucleusPdfApi
import dev.nucleusframework.pdf.PdfDocument
import dev.nucleusframework.pdf.RenderQuality
import dev.nucleusframework.pdf.passToSkiko
import dev.nucleusframework.pdf.renderPageBuffer
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.Image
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
    // pdfium writes BGRA, matching Skia's native N32 colour type on wasm — no swizzle.
    val skikoData = pixels.passToSkiko()
    val info = ImageInfo.makeN32(widthPx, heightPx, ColorAlphaType.PREMUL)
    val image = Image.makeRaster(info, skikoData, widthPx * info.bytesPerPixel)
    return Bitmap.makeFromImage(image).asComposeImageBitmap()
}
