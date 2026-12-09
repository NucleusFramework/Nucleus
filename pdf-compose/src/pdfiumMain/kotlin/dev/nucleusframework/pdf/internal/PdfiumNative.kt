@file:JvmName("PdfiumNative")
@file:Suppress("LongParameterList", "TooManyFunctions")

package dev.nucleusframework.pdf.internal

import kotlin.jvm.JvmName

// The NucleusPdf C API (src/main/native/shared/nucleus_pdf.h), declared once for every
// PDFium-backed platform, as filament-kmp and skiko do: JVM and Android reach each function
// through a JNI forwarder (nucleus_pdf_jni.c), iOS calls the C symbol directly through
// @SymbolName. Pointers are Longs; buffers come from an [InteropScope].
//
// The library must be loaded (PdfiumLibrary.ensureLoaded) before the first call.

@ExternalSymbolName("NucleusPdf_alloc")
internal external fun pdfiumAlloc(size: Int): Long

@ExternalSymbolName("NucleusPdf_free")
internal external fun pdfiumFree(ptr: Long)

@ExternalSymbolName("NucleusPdf_openDocument")
internal external fun pdfiumOpenDocument(
    data: Long,
    size: Int,
    password: Long,
    outError: Long,
): Long

@ExternalSymbolName("NucleusPdf_closeDocument")
internal external fun pdfiumCloseDocument(doc: Long)

@ExternalSymbolName("NucleusPdf_pageCount")
internal external fun pdfiumPageCount(doc: Long): Int

@ExternalSymbolName("NucleusPdf_metaText")
internal external fun pdfiumMetaText(
    doc: Long,
    tag: Long,
    out: Long,
    capacity: Int,
): Int

@ExternalSymbolName("NucleusPdf_loadPage")
internal external fun pdfiumLoadPage(
    doc: Long,
    index: Int,
): Long

@ExternalSymbolName("NucleusPdf_closePage")
internal external fun pdfiumClosePage(page: Long)

@ExternalSymbolName("NucleusPdf_pageWidth")
internal external fun pdfiumPageWidth(page: Long): Float

@ExternalSymbolName("NucleusPdf_pageHeight")
internal external fun pdfiumPageHeight(page: Long): Float

@ExternalSymbolName("NucleusPdf_renderPage")
internal external fun pdfiumRenderPage(
    page: Long,
    pixels: Long,
    width: Int,
    height: Int,
    stride: Int,
    flags: Int,
): Int

@ExternalSymbolName("NucleusPdf_charCount")
internal external fun pdfiumCharCount(page: Long): Int

@ExternalSymbolName("NucleusPdf_pageText")
internal external fun pdfiumPageText(
    page: Long,
    out: Long,
    capacity: Int,
): Int

@ExternalSymbolName("NucleusPdf_charBoxes")
internal external fun pdfiumCharBoxes(
    page: Long,
    codepoints: Long,
    boxes: Long,
    capacity: Int,
): Int

@ExternalSymbolName("NucleusPdf_textRectCount")
internal external fun pdfiumTextRectCount(page: Long): Int

@ExternalSymbolName("NucleusPdf_textRect")
internal external fun pdfiumTextRect(
    page: Long,
    index: Int,
    box: Long,
): Int

@ExternalSymbolName("NucleusPdf_textRectText")
internal external fun pdfiumTextRectText(
    page: Long,
    index: Int,
    out: Long,
    capacity: Int,
): Int

@ExternalSymbolName("NucleusPdf_linkCount")
internal external fun pdfiumLinkCount(page: Long): Int

@ExternalSymbolName("NucleusPdf_link")
internal external fun pdfiumLink(
    page: Long,
    index: Int,
    box: Long,
    destPage: Long,
    isWeb: Long,
): Int

@ExternalSymbolName("NucleusPdf_linkUri")
internal external fun pdfiumLinkUri(
    page: Long,
    index: Int,
    out: Long,
    capacity: Int,
): Int

/** `NUCLEUS_PDF_RENDER_ANNOTATIONS`: annotations and form widgets (fields, signatures). */
internal const val RENDER_ANNOTATIONS: Int = 0x01

/** `NUCLEUS_PDF_RENDER_RGBA`: R,G,B,A byte order instead of B,G,R,A. */
internal const val RENDER_RGBA: Int = 0x02

/** `NUCLEUS_PDF_ERR_PASSWORD`. */
internal const val ERR_PASSWORD: Int = 4

/** `NUCLEUS_PDF_ERR_FORMAT`. */
internal const val ERR_FORMAT: Int = 3
