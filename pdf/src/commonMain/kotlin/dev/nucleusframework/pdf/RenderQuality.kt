package dev.nucleusframework.pdf

/** Which PDFium rendering pass a page bitmap gets. */
public enum class RenderQuality {
    /** Fastest: no annotations, no form widgets. For thumbnails and the first progressive frame. */
    PREVIEW,

    /** Annotations and form widgets (fillable fields, signature appearances) included. */
    FULL,
}
