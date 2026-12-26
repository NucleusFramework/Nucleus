package dev.nucleusframework.document

/** A font that cannot be read or embedded: corrupt, unsupported outlines, or embedding forbidden by its maker. */
public class DocumentFontException(
    message: String,
) : IllegalArgumentException(message)

/** An image that cannot be read. */
public class DocumentImageException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/** What [PdfConformance] was asked for does not allow what the document does. */
public class PdfConformanceException(
    message: String,
) : IllegalStateException(message)
