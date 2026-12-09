package dev.nucleusframework.pdf

/** [openPdfDocument] was given no password, or a wrong one, for an encrypted document. */
public class PdfPasswordException : Exception("PDF is password-protected")

/** [openPdfDocument] was given bytes that are not a readable PDF. */
public class PdfFormatException : Exception("Invalid or corrupted PDF")

/** `FPDF_ERR_FORMAT`. */
internal const val ERR_FORMAT: Int = 3

/** `FPDF_ERR_PASSWORD`. */
internal const val ERR_PASSWORD: Int = 4

/** The exception [openPdfDocument] throws for PDFium's `FPDF_GetLastError` [code]. */
internal fun openError(code: Int): Exception =
    when (code) {
        ERR_PASSWORD -> PdfPasswordException()
        ERR_FORMAT -> PdfFormatException()
        else -> IllegalStateException("PDFium could not open the document (error $code)")
    }
