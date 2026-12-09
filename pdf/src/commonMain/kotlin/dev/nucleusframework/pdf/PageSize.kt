package dev.nucleusframework.pdf

/** A page's size in PDF points (1/72 inch), rotation applied. */
public data class PageSize(
    /** Width in points. */
    val widthPoints: Float,
    /** Height in points. */
    val heightPoints: Float,
) {
    /** Width over height, or 1 for a degenerate page. */
    val aspectRatio: Float get() = if (heightPoints <= 0f) 1f else widthPoints / heightPoints
}
