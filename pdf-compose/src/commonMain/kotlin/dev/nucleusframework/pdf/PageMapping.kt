package dev.nucleusframework.pdf

/**
 * Page points (origin bottom left, y up) to the pixels of a container drawing the page. A data
 * class: equal mappings must not restart the gestures keyed on them.
 */
internal data class PageMapping(
    val pageWidth: Float,
    val pageHeight: Float,
    val containerWidth: Float,
    val containerHeight: Float,
) {
    val scaleX: Float = containerWidth / pageWidth
    val scaleY: Float = containerHeight / pageHeight

    fun left(rect: PdfRect): Float = rect.left * scaleX

    fun top(rect: PdfRect): Float = containerHeight - rect.top * scaleY

    fun width(rect: PdfRect): Float = rect.width * scaleX

    fun height(rect: PdfRect): Float = (rect.top - rect.bottom) * scaleY

    fun toPageX(px: Float): Float = px / scaleX

    fun toPageY(py: Float): Float = (containerHeight - py) / scaleY
}
