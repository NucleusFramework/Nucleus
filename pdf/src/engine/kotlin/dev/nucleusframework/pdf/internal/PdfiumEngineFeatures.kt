// Offsets into PDFium's C structs, and loops bounded against hostile documents.
@file:Suppress("MagicNumber", "TooManyFunctions")

package dev.nucleusframework.pdf.internal

import dev.nucleusframework.pdf.PdfAnnotation
import dev.nucleusframework.pdf.PdfAnnotationSpec
import dev.nucleusframework.pdf.PdfAnnotationType
import dev.nucleusframework.pdf.PdfAnnotationUpdate
import dev.nucleusframework.pdf.PdfAttachment
import dev.nucleusframework.pdf.PdfBookmark
import dev.nucleusframework.pdf.PdfColor
import dev.nucleusframework.pdf.PdfDocumentInfo
import dev.nucleusframework.pdf.PdfFormEvent
import dev.nucleusframework.pdf.PdfFormEventResult
import dev.nucleusframework.pdf.PdfFormField
import dev.nucleusframework.pdf.PdfFormFieldType
import dev.nucleusframework.pdf.PdfFormOption
import dev.nucleusframework.pdf.PdfQuad
import dev.nucleusframework.pdf.PdfRect
import dev.nucleusframework.pdf.PdfSaveOptions
import dev.nucleusframework.pdf.PdfSearchMatch
import dev.nucleusframework.pdf.PdfSignature
import dev.nucleusframework.pdf.PdfStandardFont
import dev.nucleusframework.pdf.internal.PdfiumEngine.Companion.UTF16
import dev.nucleusframework.pdf.internal.PdfiumEngine.Companion.readDoubles
import dev.nucleusframework.pdf.internal.PdfiumEngine.Companion.withoutTerminator
import dev.nucleusframework.pdfium.FLAT_NORMALDISPLAY
import dev.nucleusframework.pdfium.FLAT_PRINT
import dev.nucleusframework.pdfium.FORM_ForceToKillFocus
import dev.nucleusframework.pdfium.FORM_GetFocusedAnnot
import dev.nucleusframework.pdfium.FORM_GetFocusedText
import dev.nucleusframework.pdfium.FORM_GetSelectedText
import dev.nucleusframework.pdfium.FORM_OnChar
import dev.nucleusframework.pdfium.FORM_OnKeyDown
import dev.nucleusframework.pdfium.FORM_OnKeyUp
import dev.nucleusframework.pdfium.FORM_OnLButtonDoubleClick
import dev.nucleusframework.pdfium.FORM_OnLButtonDown
import dev.nucleusframework.pdfium.FORM_OnLButtonUp
import dev.nucleusframework.pdfium.FORM_OnMouseMove
import dev.nucleusframework.pdfium.FORM_Redo
import dev.nucleusframework.pdfium.FORM_ReplaceSelection
import dev.nucleusframework.pdfium.FORM_SelectAllText
import dev.nucleusframework.pdfium.FORM_SetFocusedAnnot
import dev.nucleusframework.pdfium.FORM_SetIndexSelected
import dev.nucleusframework.pdfium.FORM_Undo
import dev.nucleusframework.pdfium.FPDFAction_GetDest
import dev.nucleusframework.pdfium.FPDFAction_GetType
import dev.nucleusframework.pdfium.FPDFAnnot_AddInkStroke
import dev.nucleusframework.pdfium.FPDFAnnot_AppendAttachmentPoints
import dev.nucleusframework.pdfium.FPDFAnnot_CountAttachmentPoints
import dev.nucleusframework.pdfium.FPDFAnnot_GetAttachmentPoints
import dev.nucleusframework.pdfium.FPDFAnnot_GetColor
import dev.nucleusframework.pdfium.FPDFAnnot_GetFlags
import dev.nucleusframework.pdfium.FPDFAnnot_GetFormControlIndex
import dev.nucleusframework.pdfium.FPDFAnnot_GetFormFieldAlternateName
import dev.nucleusframework.pdfium.FPDFAnnot_GetFormFieldFlags
import dev.nucleusframework.pdfium.FPDFAnnot_GetFormFieldName
import dev.nucleusframework.pdfium.FPDFAnnot_GetFormFieldType
import dev.nucleusframework.pdfium.FPDFAnnot_GetFormFieldValue
import dev.nucleusframework.pdfium.FPDFAnnot_GetObject
import dev.nucleusframework.pdfium.FPDFAnnot_GetObjectCount
import dev.nucleusframework.pdfium.FPDFAnnot_GetOptionCount
import dev.nucleusframework.pdfium.FPDFAnnot_GetOptionLabel
import dev.nucleusframework.pdfium.FPDFAnnot_GetRect
import dev.nucleusframework.pdfium.FPDFAnnot_GetStringValue
import dev.nucleusframework.pdfium.FPDFAnnot_GetSubtype
import dev.nucleusframework.pdfium.FPDFAnnot_IsChecked
import dev.nucleusframework.pdfium.FPDFAnnot_IsOptionSelected
import dev.nucleusframework.pdfium.FPDFAnnot_SetBorder
import dev.nucleusframework.pdfium.FPDFAnnot_SetColor
import dev.nucleusframework.pdfium.FPDFAnnot_SetRect
import dev.nucleusframework.pdfium.FPDFAnnot_SetStringValue
import dev.nucleusframework.pdfium.FPDFAttachment_GetFile
import dev.nucleusframework.pdfium.FPDFAttachment_GetName
import dev.nucleusframework.pdfium.FPDFBitmap_BGRA
import dev.nucleusframework.pdfium.FPDFBitmap_CreateEx
import dev.nucleusframework.pdfium.FPDFBitmap_Destroy
import dev.nucleusframework.pdfium.FPDFBitmap_GetBuffer
import dev.nucleusframework.pdfium.FPDFBitmap_GetStride
import dev.nucleusframework.pdfium.FPDFBookmark_GetAction
import dev.nucleusframework.pdfium.FPDFBookmark_GetDest
import dev.nucleusframework.pdfium.FPDFBookmark_GetFirstChild
import dev.nucleusframework.pdfium.FPDFBookmark_GetNextSibling
import dev.nucleusframework.pdfium.FPDFBookmark_GetTitle
import dev.nucleusframework.pdfium.FPDFCatalog_IsTagged
import dev.nucleusframework.pdfium.FPDFDest_GetDestPageIndex
import dev.nucleusframework.pdfium.FPDFDoc_GetAttachment
import dev.nucleusframework.pdfium.FPDFDoc_GetAttachmentCount
import dev.nucleusframework.pdfium.FPDFDoc_GetPageMode
import dev.nucleusframework.pdfium.FPDFImageObj_SetBitmap
import dev.nucleusframework.pdfium.FPDFImageObj_SetMatrix
import dev.nucleusframework.pdfium.FPDFPageObj_Destroy
import dev.nucleusframework.pdfium.FPDFPageObj_GetFillColor
import dev.nucleusframework.pdfium.FPDFPageObj_GetStrokeColor
import dev.nucleusframework.pdfium.FPDFPageObj_NewImageObj
import dev.nucleusframework.pdfium.FPDFPageObj_NewTextObj
import dev.nucleusframework.pdfium.FPDFPageObj_SetFillColor
import dev.nucleusframework.pdfium.FPDFPageObj_Transform
import dev.nucleusframework.pdfium.FPDFPage_CloseAnnot
import dev.nucleusframework.pdfium.FPDFPage_CreateAnnot
import dev.nucleusframework.pdfium.FPDFPage_Delete
import dev.nucleusframework.pdfium.FPDFPage_Flatten
import dev.nucleusframework.pdfium.FPDFPage_GenerateContent
import dev.nucleusframework.pdfium.FPDFPage_GetAnnot
import dev.nucleusframework.pdfium.FPDFPage_GetAnnotCount
import dev.nucleusframework.pdfium.FPDFPage_GetAnnotIndex
import dev.nucleusframework.pdfium.FPDFPage_GetRotation
import dev.nucleusframework.pdfium.FPDFPage_InsertObject
import dev.nucleusframework.pdfium.FPDFPage_New
import dev.nucleusframework.pdfium.FPDFPage_RemoveAnnot
import dev.nucleusframework.pdfium.FPDFPage_SetRotation
import dev.nucleusframework.pdfium.FPDFSignatureObj_GetContents
import dev.nucleusframework.pdfium.FPDFSignatureObj_GetDocMDPPermission
import dev.nucleusframework.pdfium.FPDFSignatureObj_GetReason
import dev.nucleusframework.pdfium.FPDFSignatureObj_GetSubFilter
import dev.nucleusframework.pdfium.FPDFSignatureObj_GetTime
import dev.nucleusframework.pdfium.FPDFText_CountRects
import dev.nucleusframework.pdfium.FPDFText_FindClose
import dev.nucleusframework.pdfium.FPDFText_FindNext
import dev.nucleusframework.pdfium.FPDFText_FindStart
import dev.nucleusframework.pdfium.FPDFText_GetRect
import dev.nucleusframework.pdfium.FPDFText_GetSchCount
import dev.nucleusframework.pdfium.FPDFText_GetSchResultIndex
import dev.nucleusframework.pdfium.FPDFText_SetText
import dev.nucleusframework.pdfium.FPDF_ANNOT_INK
import dev.nucleusframework.pdfium.FPDF_ANNOT_WIDGET
import dev.nucleusframework.pdfium.FPDF_ClosePage
import dev.nucleusframework.pdfium.FPDF_DocumentHasValidCrossReferenceTable
import dev.nucleusframework.pdfium.FPDF_FILEWRITE
import dev.nucleusframework.pdfium.FPDF_FILEWRITEHandler
import dev.nucleusframework.pdfium.FPDF_GetDocPermissions
import dev.nucleusframework.pdfium.FPDF_GetFileVersion
import dev.nucleusframework.pdfium.FPDF_GetPageLabel
import dev.nucleusframework.pdfium.FPDF_GetSecurityHandlerRevision
import dev.nucleusframework.pdfium.FPDF_GetSignatureCount
import dev.nucleusframework.pdfium.FPDF_GetSignatureObject
import dev.nucleusframework.pdfium.FPDF_INCREMENTAL
import dev.nucleusframework.pdfium.FPDF_ImportPagesByIndex
import dev.nucleusframework.pdfium.FPDF_MATCHCASE
import dev.nucleusframework.pdfium.FPDF_MATCHWHOLEWORD
import dev.nucleusframework.pdfium.FPDF_MovePages
import dev.nucleusframework.pdfium.FPDF_NO_INCREMENTAL
import dev.nucleusframework.pdfium.FPDF_REMOVE_SECURITY
import dev.nucleusframework.pdfium.FPDF_SaveAsCopy
import dev.nucleusframework.pdfium.FPDF_SaveWithVersion
import dev.nucleusframework.pdfium.FS_POINTF
import dev.nucleusframework.pdfium.FS_QUADPOINTSF
import dev.nucleusframework.pdfium.FS_RECTF
import dev.nucleusframework.pdfium.PDFACTION_GOTO
import dev.nucleusframework.pdfium.PDFACTION_URI
import dev.nucleusframework.pdfium.PdfiumMemory
import dev.nucleusframework.pdfium.allocUtf16
import dev.nucleusframework.pdfium.allocUtf8
import dev.nucleusframework.pdfium.getCLong
import dev.nucleusframework.pdfium.readBytes
import dev.nucleusframework.pdfium.readUtf16
import dev.nucleusframework.pdfium.withAlloc

// ---------------------------------------------------------------- strings

/** A UTF-16LE string PDFium writes after telling its size in bytes, terminator included. */
private inline fun wideOut(get: (buffer: Long, bytes: Long) -> Long): String? {
    val bytes = get(0L, 0L)
    if (bytes <= UTF16 || bytes > MAX_STRING_BYTES) return null
    return PdfiumMemory.withAlloc(bytes.toInt()) { buffer ->
        val written = get(buffer, bytes).coerceAtMost(bytes)
        withoutTerminator(PdfiumMemory.readUtf16(buffer, written.toInt() / UTF16)).ifEmpty { null }
    }
}

/** An ASCII string PDFium writes after telling its size in bytes, terminator included. */
private inline fun asciiOut(get: (buffer: Long, bytes: Long) -> Long): String? {
    val bytes = get(0L, 0L)
    if (bytes <= 1L || bytes > MAX_STRING_BYTES) return null
    return PdfiumMemory.withAlloc(bytes.toInt()) { buffer ->
        get(buffer, bytes)
        val ascii = PdfiumMemory.readBytes(buffer, bytes.toInt())
        val end = ascii.indexOf(0).let { if (it < 0) ascii.size else it }
        CharArray(end) { (ascii[it].toInt() and 0xFF).toChar() }.concatToString().ifEmpty { null }
    }
}

private inline fun <R> withUtf8(
    text: String,
    block: (Long) -> R,
): R {
    val pointer = PdfiumMemory.allocUtf8(text)
    try {
        return block(pointer)
    } finally {
        PdfiumMemory.free(pointer)
    }
}

private inline fun <R> withWide(
    text: String,
    block: (Long) -> R,
): R {
    val pointer = PdfiumMemory.allocUtf16(text)
    try {
        return block(pointer)
    } finally {
        PdfiumMemory.free(pointer)
    }
}

private inline fun <R> withInts(
    values: List<Int>,
    block: (Long) -> R,
): R =
    PdfiumMemory.withAlloc(maxOf(values.size, 1) * 4) { pointer ->
        values.forEachIndexed { i, v -> PdfiumMemory.setInt(pointer + i * 4L, v) }
        block(pointer)
    }

private const val MAX_STRING_BYTES = 16L * 1024 * 1024
private const val MAX_BOOKMARKS = 100_000
private const val MAX_BOOKMARK_DEPTH = 64

/** Annotations with an interior color: square, circle, polygon, polyline, line. */
private val SHAPES =
    setOf(
        PdfAnnotationType.SQUARE.ordinal,
        PdfAnnotationType.CIRCLE.ordinal,
        PdfAnnotationType.POLYGON.ordinal,
        PdfAnnotationType.POLYLINE.ordinal,
        PdfAnnotationType.LINE.ordinal,
    )

// ---------------------------------------------------------------- document

internal fun PdfiumEngine.info(): PdfDocumentInfo =
    PdfiumMemory.withAlloc(4) { version ->
        PdfDocumentInfo(
            fileVersion = if (FPDF_GetFileVersion(doc, version) != 0) PdfiumMemory.getInt(version) else 0,
            permissions = FPDF_GetDocPermissions(doc) and 0xFFFFFFFFL,
            securityHandlerRevision = FPDF_GetSecurityHandlerRevision(doc),
            pageMode = FPDFDoc_GetPageMode(doc),
            isTagged = FPDFCatalog_IsTagged(doc) != 0,
            hasValidCrossReferenceTable = FPDF_DocumentHasValidCrossReferenceTable(doc) != 0,
            attachmentCount = FPDFDoc_GetAttachmentCount(doc).coerceAtLeast(0),
            signatureCount = FPDF_GetSignatureCount(doc).coerceAtLeast(0),
        )
    }

internal fun PdfiumEngine.pageLabel(pageIndex: Int): String? {
    if (pageIndex !in 0 until pageCount) return null
    return wideOut { buffer, bytes -> FPDF_GetPageLabel(doc, pageIndex, buffer, bytes) }
}

/** The outline; a cyclic or absurdly deep one (seen in hostile files) is cut, not followed. */
internal fun PdfiumEngine.outline(): List<PdfBookmark> {
    val seen = HashSet<Long>()
    var budget = MAX_BOOKMARKS

    fun children(
        parent: Long,
        depth: Int,
    ): List<PdfBookmark> {
        if (depth > MAX_BOOKMARK_DEPTH) return emptyList()
        val out = ArrayList<PdfBookmark>()
        var bookmark = FPDFBookmark_GetFirstChild(doc, parent)
        while (bookmark != 0L && budget-- > 0 && seen.add(bookmark)) {
            val title = wideOut { buffer, bytes -> FPDFBookmark_GetTitle(bookmark, buffer, bytes) }.orEmpty()
            var pageIndex = -1
            var uri: String? = null
            var dest = FPDFBookmark_GetDest(doc, bookmark)
            val action = FPDFBookmark_GetAction(bookmark)
            if (dest == 0L && action != 0L) {
                when (FPDFAction_GetType(action)) {
                    PDFACTION_GOTO.toLong() -> dest = FPDFAction_GetDest(doc, action)
                    PDFACTION_URI.toLong() -> uri = uriPath(action)
                }
            }
            if (dest != 0L) pageIndex = FPDFDest_GetDestPageIndex(doc, dest).takeIf { it in 0 until pageCount } ?: -1
            out += PdfBookmark(title, pageIndex, uri, children(bookmark, depth + 1))
            bookmark = FPDFBookmark_GetNextSibling(doc, bookmark)
        }
        return out
    }
    return children(0L, 0)
}

internal fun PdfiumEngine.attachments(): List<PdfAttachment> =
    (0 until FPDFDoc_GetAttachmentCount(doc).coerceAtLeast(0)).map { index ->
        val attachment = FPDFDoc_GetAttachment(doc, index)
        PdfAttachment(index, wideOut { buffer, bytes -> FPDFAttachment_GetName(attachment, buffer, bytes) }.orEmpty())
    }

internal fun PdfiumEngine.attachmentBytes(index: Int): ByteArray? {
    if (index !in 0 until FPDFDoc_GetAttachmentCount(doc)) return null
    val attachment = FPDFDoc_GetAttachment(doc, index)
    if (attachment == 0L) return null
    return PdfiumMemory.withAlloc(8) { outLength ->
        if (FPDFAttachment_GetFile(attachment, 0L, 0L, outLength) == 0) return@withAlloc null
        val size = PdfiumMemory.getCLong(outLength)
        if (size !in 0..MAX_STRING_BYTES * 64) return@withAlloc null
        if (size == 0L) return@withAlloc ByteArray(0)
        PdfiumMemory.withAlloc(size.toInt()) { buffer ->
            FPDFAttachment_GetFile(attachment, buffer, size, outLength)
            PdfiumMemory.readBytes(buffer, size.toInt())
        }
    }
}

internal fun PdfiumEngine.signatures(): List<PdfSignature> =
    (0 until FPDF_GetSignatureCount(doc).coerceAtLeast(0)).mapNotNull { index ->
        val signature = FPDF_GetSignatureObject(doc, index)
        if (signature == 0L) return@mapNotNull null
        PdfSignature(
            index = index,
            reason = wideOut { buffer, bytes -> FPDFSignatureObj_GetReason(signature, buffer, bytes) },
            signingTime = asciiOut { buffer, bytes -> FPDFSignatureObj_GetTime(signature, buffer, bytes) },
            subFilter = asciiOut { buffer, bytes -> FPDFSignatureObj_GetSubFilter(signature, buffer, bytes) },
            contentsSize = FPDFSignatureObj_GetContents(signature, 0L, 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            docMdpPermission = FPDFSignatureObj_GetDocMDPPermission(signature),
        )
    }

// ---------------------------------------------------------------- search

internal fun PdfiumEngine.search(
    query: String,
    matchCase: Boolean,
    wholeWord: Boolean,
    fromPage: Int,
    toPage: Int,
    limit: Int,
): List<PdfSearchMatch> {
    if (query.isEmpty()) return emptyList()
    val matches = ArrayList<PdfSearchMatch>()
    val flags = (if (matchCase) FPDF_MATCHCASE else 0) or (if (wholeWord) FPDF_MATCHWHOLEWORD else 0)
    val box = DoubleArray(4)
    withWide(query) { what ->
        PdfiumMemory.withAlloc(PdfiumEngine.SCRATCH) { scratch ->
            val pages = fromPage.coerceAtLeast(0)..toPage.coerceAtMost(pageCount - 1)
            for (pageIndex in pages.takeWhile { matches.size < limit }) {
                withTextPage(pageIndex) { text ->
                    val find = FPDFText_FindStart(text, what, flags.toLong(), 0)
                    if (find == 0L) return@withTextPage
                    try {
                        while (matches.size < limit && FPDFText_FindNext(find) != 0) {
                            val start = FPDFText_GetSchResultIndex(find)
                            val count = FPDFText_GetSchCount(find)
                            val rects =
                                (0 until FPDFText_CountRects(text, start, count).coerceAtLeast(0)).mapNotNull { r ->
                                    // left, top, right, bottom
                                    if (FPDFText_GetRect(text, r, scratch, scratch + 8, scratch + 16, scratch + 24) ==
                                        0
                                    ) {
                                        return@mapNotNull null
                                    }
                                    readDoubles(scratch, box)
                                    PdfRect(box[0].toFloat(), box[3].toFloat(), box[2].toFloat(), box[1].toFloat())
                                }
                            matches += PdfSearchMatch(pageIndex, start, count, rects)
                        }
                    } finally {
                        FPDFText_FindClose(find)
                    }
                }
            }
        }
    }
    return matches
}

// ---------------------------------------------------------------- annotations

private fun readRect(rect: FS_RECTF): PdfRect = PdfRect(rect.left, rect.bottom, rect.right, rect.top)

private fun writeRect(
    rect: FS_RECTF,
    value: PdfRect,
) {
    rect.left = value.left
    rect.bottom = value.bottom
    rect.right = value.right
    rect.top = value.top
}

/**
 * Color [type] (0 stroke `C`, 1 interior `IC`). Once the annotation has an appearance stream
 * (PDFium makes one when it draws it) `FPDFAnnot_GetColor` refuses, and the color is read from
 * the appearance's first object instead: its fill for highlights and interiors, else its stroke.
 */
private fun annotColor(
    annot: Long,
    type: Int,
    subtype: Int,
): PdfColor? =
    PdfiumMemory.withAlloc(16) { c ->
        fun read() =
            PdfColor(
                PdfiumMemory.getInt(c),
                PdfiumMemory.getInt(c + 4),
                PdfiumMemory.getInt(c + 8),
                PdfiumMemory.getInt(c + 12),
            )
        if (FPDFAnnot_GetColor(annot, type, c, c + 4, c + 8, c + 12) != 0) return@withAlloc read()
        if (FPDFAnnot_GetObjectCount(annot) <= 0) return@withAlloc null
        val obj = FPDFAnnot_GetObject(annot, 0)
        if (obj == 0L) return@withAlloc null
        val fill = type == 1 || subtype == PdfAnnotationType.HIGHLIGHT.ordinal
        val ok =
            if (fill) {
                FPDFPageObj_GetFillColor(obj, c, c + 4, c + 8, c + 12)
            } else {
                FPDFPageObj_GetStrokeColor(obj, c, c + 4, c + 8, c + 12)
            }
        if (ok != 0) read() else null
    }

private fun annotString(
    annot: Long,
    key: String,
): String? = withUtf8(key) { k -> wideOut { buffer, bytes -> FPDFAnnot_GetStringValue(annot, k, buffer, bytes) } }

private fun setAnnotString(
    annot: Long,
    key: String,
    value: String,
) {
    withUtf8(key) { k -> withWide(value) { v -> FPDFAnnot_SetStringValue(annot, k, v) } }
}

private fun PdfiumEngine.formField(annot: Long): PdfFormField? {
    if (form == 0L) return null
    val type = FPDFAnnot_GetFormFieldType(form, annot)
    if (type < 0) return null
    val options =
        (0 until FPDFAnnot_GetOptionCount(form, annot).coerceAtLeast(0)).map { i ->
            PdfFormOption(
                wideOut { buffer, bytes -> FPDFAnnot_GetOptionLabel(form, annot, i, buffer, bytes) }.orEmpty(),
                FPDFAnnot_IsOptionSelected(form, annot, i) != 0,
            )
        }
    return PdfFormField(
        name = wideOut { buffer, bytes -> FPDFAnnot_GetFormFieldName(form, annot, buffer, bytes) }.orEmpty(),
        type = PdfFormFieldType.entries.getOrElse(type) { PdfFormFieldType.UNKNOWN },
        value = wideOut { buffer, bytes -> FPDFAnnot_GetFormFieldValue(form, annot, buffer, bytes) }.orEmpty(),
        flags = FPDFAnnot_GetFormFieldFlags(form, annot),
        isChecked = FPDFAnnot_IsChecked(form, annot) != 0,
        options = options,
        alternateName = wideOut { buffer, bytes -> FPDFAnnot_GetFormFieldAlternateName(form, annot, buffer, bytes) },
        controlIndex = FPDFAnnot_GetFormControlIndex(form, annot),
    )
}

internal fun PdfiumEngine.annotations(pageIndex: Int): List<PdfAnnotation> {
    val page = page(pageIndex) ?: return emptyList()
    // A check box reads as unchecked until the form layer has loaded its page.
    formPage(page)
    val rect = FS_RECTF.alloc()
    val quad = FS_QUADPOINTSF.alloc()
    try {
        return (0 until FPDFPage_GetAnnotCount(page.handle).coerceAtLeast(0)).mapNotNull { index ->
            val annot = FPDFPage_GetAnnot(page.handle, index)
            if (annot == 0L) return@mapNotNull null
            try {
                val subtype = FPDFAnnot_GetSubtype(annot)
                val bounds =
                    if (FPDFAnnot_GetRect(annot, rect.pointer) !=
                        0
                    ) {
                        readRect(rect)
                    } else {
                        PdfRect(0f, 0f, 0f, 0f)
                    }
                val quads =
                    (0L until FPDFAnnot_CountAttachmentPoints(annot).coerceIn(0L, 10_000L)).mapNotNull { q ->
                        if (FPDFAnnot_GetAttachmentPoints(annot, q, quad.pointer) == 0) return@mapNotNull null
                        PdfQuad(quad.x1, quad.y1, quad.x2, quad.y2, quad.x3, quad.y3, quad.x4, quad.y4)
                    }
                PdfAnnotation(
                    index = index,
                    type = PdfAnnotationType.entries.getOrElse(subtype) { PdfAnnotationType.UNKNOWN },
                    rect = bounds,
                    contents = annotString(annot, "Contents"),
                    author = annotString(annot, "T"),
                    color = annotColor(annot, 0, subtype),
                    interiorColor = if (subtype in SHAPES) annotColor(annot, 1, subtype) else null,
                    quadPoints = quads,
                    flags = FPDFAnnot_GetFlags(annot),
                    formField = if (subtype == FPDF_ANNOT_WIDGET) formField(annot) else null,
                )
            } finally {
                FPDFPage_CloseAnnot(annot)
            }
        }
    } finally {
        PdfiumMemory.free(rect.pointer)
        PdfiumMemory.free(quad.pointer)
    }
}

private fun applyAnnotation(
    annot: Long,
    rect: PdfRect?,
    color: PdfColor?,
    interiorColor: PdfColor?,
    contents: String?,
    author: String?,
) {
    if (rect != null) {
        val r = FS_RECTF.alloc()
        writeRect(r, rect)
        FPDFAnnot_SetRect(annot, r.pointer)
        PdfiumMemory.free(r.pointer)
    }
    color?.let { FPDFAnnot_SetColor(annot, 0, it.red, it.green, it.blue, it.alpha) }
    interiorColor?.let { FPDFAnnot_SetColor(annot, 1, it.red, it.green, it.blue, it.alpha) }
    contents?.let { setAnnotString(annot, "Contents", it) }
    author?.let { setAnnotString(annot, "T", it) }
}

/** Adds an annotation; its index, or -1 when PDFium refuses the subtype. */
internal fun PdfiumEngine.addAnnotation(
    pageIndex: Int,
    spec: PdfAnnotationSpec,
): Int {
    val page = page(pageIndex) ?: return -1
    val annot = FPDFPage_CreateAnnot(page.handle, spec.type.ordinal)
    if (annot == 0L) return -1
    try {
        applyAnnotation(annot, spec.rect, spec.color, spec.interiorColor, spec.contents, spec.author)
        if (spec.quadPoints.isNotEmpty()) {
            val q = FS_QUADPOINTSF.alloc()
            for (quad in spec.quadPoints) {
                q.x1 = quad.x1
                q.y1 = quad.y1
                q.x2 = quad.x2
                q.y2 = quad.y2
                q.x3 = quad.x3
                q.y3 = quad.y3
                q.x4 = quad.x4
                q.y4 = quad.y4
                FPDFAnnot_AppendAttachmentPoints(annot, q.pointer)
            }
            PdfiumMemory.free(q.pointer)
        }
        if (spec.type.ordinal == FPDF_ANNOT_INK) {
            for (stroke in spec.inkStrokes) {
                if (stroke.isEmpty()) continue
                PdfiumMemory.withAlloc(stroke.size * FS_POINTF.SIZE) { points ->
                    stroke.forEachIndexed { i, p ->
                        val point = FS_POINTF(points + i.toLong() * FS_POINTF.SIZE)
                        point.x = p.x
                        point.y = p.y
                    }
                    FPDFAnnot_AddInkStroke(annot, points, stroke.size.toLong())
                }
            }
        }
        spec.borderWidth?.let { FPDFAnnot_SetBorder(annot, 0f, 0f, it) }
        return FPDFPage_GetAnnotIndex(page.handle, annot)
    } finally {
        FPDFPage_CloseAnnot(annot)
        invalidatePage(pageIndex)
    }
}

internal fun PdfiumEngine.updateAnnotation(
    pageIndex: Int,
    index: Int,
    update: PdfAnnotationUpdate,
): Boolean {
    val page = page(pageIndex) ?: return false
    val annot = FPDFPage_GetAnnot(page.handle, index)
    if (annot == 0L) return false
    try {
        applyAnnotation(annot, update.rect, update.color, update.interiorColor, update.contents, update.author)
    } finally {
        FPDFPage_CloseAnnot(annot)
        invalidatePage(pageIndex)
    }
    return true
}

internal fun PdfiumEngine.removeAnnotation(
    pageIndex: Int,
    index: Int,
): Boolean {
    val page = page(pageIndex) ?: return false
    // The form layer holds widgets of the page: it lets go of them first.
    invalidatePage(pageIndex)
    val reloaded = page(pageIndex) ?: return false
    return (FPDFPage_RemoveAnnot(reloaded.handle, index) != 0).also { invalidatePage(pageIndex) }
}

// ---------------------------------------------------------------- forms

private inline fun PdfiumEngine.withFocusedWidget(
    pageIndex: Int,
    index: Int,
    block: (page: Long) -> Unit,
): Boolean {
    if (form == 0L) return false
    val page = page(pageIndex) ?: return false
    formPage(page)
    val annot = FPDFPage_GetAnnot(page.handle, index)
    if (annot == 0L) return false
    try {
        if (FORM_SetFocusedAnnot(form, annot) == 0) return false
        block(page.handle)
        FORM_ForceToKillFocus(form)
    } finally {
        FPDFPage_CloseAnnot(annot)
    }
    forms.drain()
    return true
}

internal fun PdfiumEngine.setFormFieldText(
    pageIndex: Int,
    index: Int,
    value: String,
): Boolean =
    withFocusedWidget(pageIndex, index) { page ->
        FORM_SelectAllText(form, page)
        withWide(value) { FORM_ReplaceSelection(form, page, it) }
    }

internal fun PdfiumEngine.setFormFieldChecked(
    pageIndex: Int,
    index: Int,
    checked: Boolean,
): Boolean {
    val annotation = annotations(pageIndex).getOrNull(index) ?: return false
    val field = annotation.formField ?: return false
    if (field.isChecked == checked) return true
    if (field.isReadOnly) return false
    // A click in the middle of the widget, as a user toggles it.
    val page = page(pageIndex) ?: return false
    formPage(page)
    forms.currentPage = page.handle
    val x = ((annotation.rect.left + annotation.rect.right) / 2).toDouble()
    val y = ((annotation.rect.bottom + annotation.rect.top) / 2).toDouble()
    FORM_OnLButtonDown(form, page.handle, 0, x, y)
    FORM_OnLButtonUp(form, page.handle, 0, x, y)
    FORM_ForceToKillFocus(form)
    forms.drain()
    return annotations(pageIndex).getOrNull(index)?.formField?.isChecked == checked
}

internal fun PdfiumEngine.selectFormFieldOption(
    pageIndex: Int,
    index: Int,
    option: Int,
    selected: Boolean,
): Boolean =
    withFocusedWidget(pageIndex, index) { page -> FORM_SetIndexSelected(form, page, option, if (selected) 1 else 0) }

@Suppress("CyclomaticComplexMethod") // One branch per event type.
internal fun PdfiumEngine.formEvent(
    pageIndex: Int,
    event: PdfFormEvent,
): PdfFormEventResult {
    val page = page(pageIndex)
    if (form == 0L || page == null) {
        return PdfFormEventResult(false, emptyList(), false, -1, null, null, emptyList(), -1, 0)
    }
    formPage(page)
    forms.currentPage = page.handle
    val h = page.handle
    val m = event.modifiers
    val handled =
        when (event) {
            // PDFium makes a widget interactive when the pointer enters it (FORM_OnMouseMove):
            // a press with no move before it (touch, a script) would be dropped, and its release
            // would go to the field that has the focus.
            is PdfFormEvent.MouseDown -> {
                FORM_OnMouseMove(form, h, m, event.x.toDouble(), event.y.toDouble())
                FORM_OnLButtonDown(form, h, m, event.x.toDouble(), event.y.toDouble())
            }
            is PdfFormEvent.MouseUp -> FORM_OnLButtonUp(form, h, m, event.x.toDouble(), event.y.toDouble())
            is PdfFormEvent.MouseMove -> FORM_OnMouseMove(form, h, m, event.x.toDouble(), event.y.toDouble())
            is PdfFormEvent.DoubleClick -> {
                FORM_OnMouseMove(form, h, m, event.x.toDouble(), event.y.toDouble())
                FORM_OnLButtonDoubleClick(form, h, m, event.x.toDouble(), event.y.toDouble())
            }
            is PdfFormEvent.KeyDown -> FORM_OnKeyDown(form, h, event.keyCode, m)
            is PdfFormEvent.KeyUp -> FORM_OnKeyUp(form, h, event.keyCode, m)
            is PdfFormEvent.Char -> FORM_OnChar(form, h, event.char, m)
            is PdfFormEvent.ReplaceSelection -> withWide(event.text) { FORM_ReplaceSelection(form, h, it) }.let { 1 }
            is PdfFormEvent.SelectAll -> FORM_SelectAllText(form, h)
            is PdfFormEvent.Undo -> FORM_Undo(form, h)
            is PdfFormEvent.Redo -> FORM_Redo(form, h)
            is PdfFormEvent.KillFocus -> FORM_ForceToKillFocus(form)
        } != 0
    val report = forms.drain()
    var focused = -1
    var focusedText: String? = null
    var selectedText: String? = null
    PdfiumMemory.withAlloc(16) { out ->
        if (FORM_GetFocusedAnnot(form, out, out + 8) != 0) {
            val annot = PdfiumMemory.getPointer(out + 8)
            if (annot != 0L) {
                if (PdfiumMemory.getInt(out) == pageIndex) focused = FPDFPage_GetAnnotIndex(h, annot)
                FPDFPage_CloseAnnot(annot)
            }
        }
    }
    if (focused >= 0) {
        focusedText = wideOut { buffer, bytes -> FORM_GetFocusedText(form, h, buffer, bytes) }
        selectedText = wideOut { buffer, bytes -> FORM_GetSelectedText(form, h, buffer, bytes) }
    }
    return PdfFormEventResult(
        handled = handled,
        invalidatedPages = report.invalidated,
        changed = report.changed,
        focusedAnnotationIndex = focused,
        focusedText = focusedText,
        selectedText = selectedText,
        uris = report.uris,
        goToPage = report.goToPage.takeIf { it in 0 until pageCount } ?: -1,
        cursor = report.cursor,
    )
}

// ---------------------------------------------------------------- pages

internal fun PdfiumEngine.pageRotation(pageIndex: Int): Int =
    page(pageIndex)?.let { FPDFPage_GetRotation(it.handle) } ?: 0

internal fun PdfiumEngine.rotatePage(
    pageIndex: Int,
    quarterTurns: Int,
): Boolean {
    val page = page(pageIndex) ?: return false
    FPDFPage_SetRotation(page.handle, ((quarterTurns % 4) + 4) % 4)
    invalidatePage(pageIndex)
    return true
}

internal fun PdfiumEngine.deletePage(pageIndex: Int): Boolean {
    if (pageIndex !in 0 until pageCount) return false
    pagesChanged() // nothing may hold the page being deleted
    FPDFPage_Delete(doc, pageIndex)
    pagesChanged()
    return true
}

internal fun PdfiumEngine.insertBlankPage(
    at: Int,
    width: Float,
    height: Float,
): Boolean {
    pagesChanged()
    val page = FPDFPage_New(doc, at.coerceIn(0, pageCount), width.toDouble(), height.toDouble())
    if (page != 0L) FPDF_ClosePage(page)
    pagesChanged()
    return page != 0L
}

internal fun PdfiumEngine.movePages(
    pageIndices: List<Int>,
    destination: Int,
): Boolean {
    pagesChanged()
    val moved = withInts(pageIndices) { FPDF_MovePages(doc, it, pageIndices.size.toLong(), destination) } != 0
    pagesChanged()
    return moved
}

internal fun PdfiumEngine.importPages(
    source: PdfiumEngine,
    pageIndices: List<Int>?,
    at: Int,
): Boolean {
    pagesChanged()
    val ok =
        if (pageIndices == null) {
            FPDF_ImportPagesByIndex(doc, source.doc, 0L, 0L, at.coerceIn(0, pageCount))
        } else {
            withInts(pageIndices) {
                FPDF_ImportPagesByIndex(doc, source.doc, it, pageIndices.size.toLong(), at.coerceIn(0, pageCount))
            }
        } != 0
    pagesChanged()
    return ok
}

/** Merges annotations and form fields into the page content; false when there was nothing to flatten. */
internal fun PdfiumEngine.flattenPage(
    pageIndex: Int,
    forPrint: Boolean,
): Boolean {
    invalidatePage(pageIndex) // the form layer lets go of the widgets first
    val page = page(pageIndex) ?: return false
    val result = FPDFPage_Flatten(page.handle, if (forPrint) FLAT_PRINT else FLAT_NORMALDISPLAY)
    invalidatePage(pageIndex)
    return result == 1 // FLATTEN_SUCCESS
}

internal fun PdfiumEngine.addText(
    pageIndex: Int,
    text: String,
    x: Float,
    y: Float,
    fontSize: Float,
    font: PdfStandardFont,
    color: PdfColor,
): Boolean {
    val page = page(pageIndex) ?: return false
    val obj = withUtf8(font.pdfName) { FPDFPageObj_NewTextObj(doc, it, fontSize) }
    if (obj == 0L) return false
    if (withWide(text) { FPDFText_SetText(obj, it) } == 0) {
        FPDFPageObj_Destroy(obj)
        return false
    }
    FPDFPageObj_SetFillColor(obj, color.red, color.green, color.blue, color.alpha)
    FPDFPageObj_Transform(obj, 1.0, 0.0, 0.0, 1.0, x.toDouble(), y.toDouble())
    FPDFPage_InsertObject(page.handle, obj)
    FPDFPage_GenerateContent(page.handle)
    invalidatePage(pageIndex)
    return true
}

/** Draws [rgba] ([width] × [height], R,G,B,A) stretched over [rect]. */
internal fun PdfiumEngine.addImage(
    pageIndex: Int,
    rect: PdfRect,
    width: Int,
    height: Int,
    rgba: ByteArray,
): Boolean {
    if (width <= 0 || height <= 0 || rgba.size < width * height * 4) return false
    val page = page(pageIndex) ?: return false
    val bitmap = FPDFBitmap_CreateEx(width, height, FPDFBitmap_BGRA, 0L, 0)
    if (bitmap == 0L) return false
    try {
        val stride = FPDFBitmap_GetStride(bitmap)
        val buffer = FPDFBitmap_GetBuffer(bitmap)
        val row = ByteArray(width * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = (y * width + x) * 4
                row[x * 4] = rgba[i + 2]
                row[x * 4 + 1] = rgba[i + 1]
                row[x * 4 + 2] = rgba[i]
                row[x * 4 + 3] = rgba[i + 3]
            }
            PdfiumMemory.write(buffer + y.toLong() * stride, row)
        }
        val obj = FPDFPageObj_NewImageObj(doc)
        if (obj == 0L) return false
        if (FPDFImageObj_SetBitmap(0L, 0, obj, bitmap) == 0) {
            FPDFPageObj_Destroy(obj)
            return false
        }
        FPDFImageObj_SetMatrix(
            obj,
            rect.width.toDouble(),
            0.0,
            0.0,
            rect.height.toDouble(),
            rect.left.toDouble(),
            rect.bottom.toDouble(),
        )
        FPDFPage_InsertObject(page.handle, obj)
        FPDFPage_GenerateContent(page.handle)
    } finally {
        FPDFBitmap_Destroy(bitmap)
    }
    invalidatePage(pageIndex)
    return true
}

// ---------------------------------------------------------------- save

/** The document as a PDF file, through an `FPDF_FILEWRITE` callback. */
internal fun PdfiumEngine.save(options: PdfSaveOptions): ByteArray? {
    if (form != 0L) FORM_ForceToKillFocus(form) // commits the field being edited
    var out = ByteArray(64 * 1024)
    var size = 0
    val writer =
        FPDF_FILEWRITE.create(
            FPDF_FILEWRITEHandler().apply {
                WriteBlock = { _, data, length ->
                    val n = length.toInt()
                    if (size + n > out.size) out = out.copyOf(maxOf(out.size * 2, size + n))
                    PdfiumMemory.read(data, out, size, n)
                    size += n
                    1
                }
            },
        )
    writer.version = 1
    val flags =
        when {
            options.removeSecurity -> FPDF_REMOVE_SECURITY
            options.incremental -> FPDF_INCREMENTAL
            else -> FPDF_NO_INCREMENTAL
        }.toLong()
    val ok =
        try {
            val version = options.version
            if (version !=
                null
            ) {
                FPDF_SaveWithVersion(doc, writer.pointer, flags, version)
            } else {
                FPDF_SaveAsCopy(doc, writer.pointer, flags)
            }
        } finally {
            writer.release()
        }
    return if (ok != 0) out.copyOf(size) else null
}
