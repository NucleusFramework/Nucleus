package dev.nucleusframework.pdf.internal

import dev.nucleusframework.pdf.PdfRequest
import dev.nucleusframework.pdf.PdfRequest.Companion.json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.io.encoding.Base64

/**
 * Runs [request] on this document; the result as JSON. Requests answered with bytes go through
 * [executeBytes]. Called on PDFium's thread (JVM, Android, iOS) or in the web worker.
 */
@Suppress("CyclomaticComplexMethod") // One branch per request type.
internal fun PdfiumEngine.execute(request: PdfRequest): JsonElement {
    if (isClosed) return JsonNull
    return when (request) {
        PdfRequest.Info -> json.encodeToJsonElement(info())
        PdfRequest.Outline -> json.encodeToJsonElement(outline())
        is PdfRequest.PageLabel -> json.encodeToJsonElement(pageLabel(request.pageIndex))
        is PdfRequest.Search ->
            json.encodeToJsonElement(
                search(
                    request.query,
                    request.matchCase,
                    request.wholeWord,
                    request.fromPage,
                    request.toPage,
                    request.limit,
                ),
            )
        PdfRequest.Attachments -> json.encodeToJsonElement(attachments())
        PdfRequest.Signatures -> json.encodeToJsonElement(signatures())
        is PdfRequest.PageRotation -> json.encodeToJsonElement(pageRotation(request.pageIndex))
        is PdfRequest.Annotations -> json.encodeToJsonElement(annotations(request.pageIndex))
        is PdfRequest.AddAnnotation -> json.encodeToJsonElement(addAnnotation(request.pageIndex, request.spec))
        is PdfRequest.UpdateAnnotation ->
            json.encodeToJsonElement(updateAnnotation(request.pageIndex, request.index, request.update))
        is PdfRequest.RemoveAnnotation -> json.encodeToJsonElement(removeAnnotation(request.pageIndex, request.index))
        is PdfRequest.SetFormFieldText ->
            json.encodeToJsonElement(setFormFieldText(request.pageIndex, request.index, request.value))
        is PdfRequest.SetFormFieldChecked ->
            json.encodeToJsonElement(setFormFieldChecked(request.pageIndex, request.index, request.checked))
        is PdfRequest.SelectFormFieldOption ->
            json.encodeToJsonElement(
                selectFormFieldOption(request.pageIndex, request.index, request.option, request.selected),
            )
        is PdfRequest.FormEvent -> json.encodeToJsonElement(formEvent(request.pageIndex, request.event))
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
            edited(
                addImage(
                    request.pageIndex,
                    request.rect,
                    request.width,
                    request.height,
                    Base64.decode(request.rgbaBase64),
                ),
            )
        is PdfRequest.AttachmentBytes, is PdfRequest.Save -> throw IllegalArgumentException(
            "$request answers with bytes",
        )
    }
}

/** Runs a request answered with bytes; null when PDFium could not produce them. */
internal fun PdfiumEngine.executeBytes(request: PdfRequest): ByteArray? {
    if (isClosed) return null
    return when (request) {
        is PdfRequest.AttachmentBytes -> attachmentBytes(request.index)
        is PdfRequest.Save -> save(request.options)
        else -> throw IllegalArgumentException("$request answers with JSON")
    }
}

private fun PdfiumEngine.edited(ok: Boolean): JsonElement = json.encodeToJsonElement(PdfRequest.Edited(ok, pageCount))
