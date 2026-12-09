package dev.nucleusframework.pdf.internal

import androidx.compose.ui.graphics.ImageBitmap
import dev.nucleusframework.pdf.PdfDocument
import dev.nucleusframework.pdf.RenderQuality

/**
 * Renders page [pageIndex] of [this] into a Compose bitmap, with no copy of the pixels: PDFium
 * draws into the Skia or Android bitmap itself on JVM, Android and iOS, and the worker's buffer
 * goes straight into Skia's memory on the web. Null when the page cannot be rendered (closed
 * document, page that does not load, bitmap that cannot be allocated); never throws for those,
 * since callers run in composition effects.
 */
internal expect suspend fun PdfDocument.renderImageBitmap(
    pageIndex: Int,
    widthPx: Int,
    heightPx: Int,
    quality: RenderQuality,
): ImageBitmap?
