package dev.nucleusframework.pdf.internal

import dev.nucleusframework.pdf.PdfRequest
import dev.nucleusframework.pdf.PdfRequest.Companion.json
import dev.nucleusframework.pdf.resultSerializer

/**
 * Runs [request] on this document and returns its result as the typed value
 * [PdfRequest.resultSerializer] describes (a [PdfRequest.Edited] for page edits). JVM, Android
 * and iOS hand that value straight back to [dev.nucleusframework.pdf.PdfDocument]: no JSON on
 * the way. Requests answered with bytes go through [executeBytes]. Called on PDFium's thread.
 */
@Suppress("CyclomaticComplexMethod") // One branch per request type.
internal fun PdfiumEngine.run(request: PdfRequest): Any? =
    when (request) {
        PdfRequest.Info -> info()
        PdfRequest.Outline -> outline()
        is PdfRequest.PageLabel -> pageLabel(request.pageIndex)
        is PdfRequest.Search ->
            search(request.query, request.matchCase, request.wholeWord, request.fromPage, request.toPage, request.limit)
        PdfRequest.Attachments -> attachments()
        PdfRequest.Signatures -> signatures()
        is PdfRequest.PageRotation -> pageRotation(request.pageIndex)
        is PdfRequest.Annotations -> annotations(request.pageIndex)
        is PdfRequest.AddAnnotation -> addAnnotation(request.pageIndex, request.spec)
        is PdfRequest.UpdateAnnotation -> updateAnnotation(request.pageIndex, request.index, request.update)
        is PdfRequest.RemoveAnnotation -> removeAnnotation(request.pageIndex, request.index)
        is PdfRequest.SetFormFieldText -> setFormFieldText(request.pageIndex, request.index, request.value)
        is PdfRequest.SetFormFieldChecked -> setFormFieldChecked(request.pageIndex, request.index, request.checked)
        is PdfRequest.SelectFormFieldOption ->
            selectFormFieldOption(request.pageIndex, request.index, request.option, request.selected)
        is PdfRequest.FormEvent -> formEvent(request.pageIndex, request.event)
        is PdfRequest.RotatePage -> edited(rotatePage(request.pageIndex, request.quarterTurns))
        is PdfRequest.DeletePage -> edited(deletePage(request.pageIndex))
        is PdfRequest.InsertBlankPage -> edited(insertBlankPage(request.at, request.width, request.height))
        is PdfRequest.MovePages -> edited(movePages(request.pageIndices, request.destination))
        is PdfRequest.ImportPages -> {
            val source = PdfiumEngine.byId[request.sourceId]
            edited(source != null && importPages(source, request.pageIndices, request.at))
        }
        is PdfRequest.FlattenPage -> edited(flattenPage(request.pageIndex, request.forPrint))
        is PdfRequest.AddText ->
            edited(
                addText(
                    request.pageIndex,
                    request.text,
                    request.x,
                    request.y,
                    request.fontSize,
                    request.font,
                    request.color,
                ),
            )
        is PdfRequest.AddImage ->
            edited(addImage(request.pageIndex, request.rect, request.width, request.height, request.rgba))
        is PdfRequest.AttachmentBytes, is PdfRequest.Save -> throw IllegalArgumentException(
            "$request answers with bytes",
        )
    }

/**
 * [run] for the web's worker: the result as JSON text, `null` once the document is closed.
 * Written straight to a string, with no JSON tree in between.
 */
internal fun PdfiumEngine.execute(request: PdfRequest): String =
    if (isClosed) "null" else json.encodeToString(request.resultSerializer(), run(request))

/** Runs a request answered with bytes; null when PDFium could not produce them. */
internal fun PdfiumEngine.executeBytes(request: PdfRequest): ByteArray? {
    if (isClosed) return null
    return when (request) {
        is PdfRequest.AttachmentBytes -> attachmentBytes(request.index)
        is PdfRequest.Save -> save(request.options)
        else -> throw IllegalArgumentException("$request answers with JSON")
    }
}

private fun PdfiumEngine.edited(ok: Boolean): PdfRequest.Edited = PdfRequest.Edited(ok, pageCount)
