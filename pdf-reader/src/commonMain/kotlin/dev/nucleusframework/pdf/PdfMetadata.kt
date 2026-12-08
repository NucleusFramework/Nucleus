package dev.nucleusframework.pdf

/** The document information dictionary; a field is null when the document does not set it. */
public data class PdfMetadata(
    /** The document's title. */
    val title: String? = null,
    /** The person who wrote it. */
    val author: String? = null,
    /** Its subject. */
    val subject: String? = null,
    /** Keywords, as the document lists them. */
    val keywords: String? = null,
    /** The application that created the original document. */
    val creator: String? = null,
    /** The application that converted it to PDF. */
    val producer: String? = null,
)
