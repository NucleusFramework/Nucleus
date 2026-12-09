package dev.nucleusframework.pdf

/** Why a [PdfReaderState] could not open its document, exposed as [PdfReaderState.error]. */
public sealed class PdfError(
    /** A human-readable description, in English. */
    public open val message: String,
    /** The underlying failure, when there is one. */
    public open val cause: Throwable? = null,
) {
    /** The bytes are not a PDF, or a damaged one. */
    public data class InvalidFormat(
        override val message: String = "Invalid or corrupted PDF",
    ) : PdfError(message)

    /** The document is encrypted and the password is missing or wrong: open it again with one. */
    public data class PasswordRequired(
        override val message: String = "PDF is password-protected",
    ) : PdfError(message)

    /** PDFium failed for another reason. */
    public data class NativeFailure(
        override val message: String,
        override val cause: Throwable? = null,
    ) : PdfError(message, cause)

    /** The document could not be read. */
    public data class Io(
        override val message: String,
        override val cause: Throwable? = null,
    ) : PdfError(message, cause)
}

/** Thrown by a backend's open when the password is missing or wrong. */
internal class PdfPasswordException : Exception("PDF is password-protected")

/** Thrown by a backend's open when the bytes are not a readable PDF. */
internal class PdfFormatException : Exception("Invalid or corrupted PDF")
