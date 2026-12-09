package dev.nucleusframework.pdf

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * An operation of [PdfDocument] beyond rendering and text: one shape for every platform. JVM,
 * Android and iOS run it on the PDFium dispatcher; the web sends it, as JSON, to the worker,
 * which runs the same code (`PdfiumEngine.execute`). The result comes back as JSON too.
 */
@Serializable
internal sealed interface PdfRequest {
    @Serializable
    data object Info : PdfRequest

    @Serializable
    data object Outline : PdfRequest

    @Serializable
    data class PageLabel(
        val pageIndex: Int,
    ) : PdfRequest

    @Serializable
    data class Search(
        val query: String,
        val matchCase: Boolean,
        val wholeWord: Boolean,
        val fromPage: Int,
        val toPage: Int,
        val limit: Int,
    ) : PdfRequest

    @Serializable
    data object Attachments : PdfRequest

    /** Answered with bytes. */
    @Serializable
    data class AttachmentBytes(
        val index: Int,
    ) : PdfRequest

    @Serializable
    data object Signatures : PdfRequest

    @Serializable
    data class PageRotation(
        val pageIndex: Int,
    ) : PdfRequest

    @Serializable
    data class Annotations(
        val pageIndex: Int,
    ) : PdfRequest

    @Serializable
    data class AddAnnotation(
        val pageIndex: Int,
        val spec: PdfAnnotationSpec,
    ) : PdfRequest

    @Serializable
    data class UpdateAnnotation(
        val pageIndex: Int,
        val index: Int,
        val update: PdfAnnotationUpdate,
    ) : PdfRequest

    @Serializable
    data class RemoveAnnotation(
        val pageIndex: Int,
        val index: Int,
    ) : PdfRequest

    @Serializable
    data class SetFormFieldText(
        val pageIndex: Int,
        val index: Int,
        val value: String,
    ) : PdfRequest

    @Serializable
    data class SetFormFieldChecked(
        val pageIndex: Int,
        val index: Int,
        val checked: Boolean,
    ) : PdfRequest

    @Serializable
    data class SelectFormFieldOption(
        val pageIndex: Int,
        val index: Int,
        val option: Int,
        val selected: Boolean,
    ) : PdfRequest

    @Serializable
    data class FormEvent(
        val pageIndex: Int,
        val event: PdfFormEvent,
    ) : PdfRequest

    @Serializable
    data class RotatePage(
        val pageIndex: Int,
        val quarterTurns: Int,
    ) : PdfRequest

    @Serializable
    data class DeletePage(
        val pageIndex: Int,
    ) : PdfRequest

    @Serializable
    data class InsertBlankPage(
        val at: Int,
        val width: Float,
        val height: Float,
    ) : PdfRequest

    @Serializable
    data class MovePages(
        val pageIndices: List<Int>,
        val destination: Int,
    ) : PdfRequest

    @Serializable
    data class ImportPages(
        val sourceId: Int,
        val pageIndices: List<Int>?,
        val at: Int,
    ) : PdfRequest

    @Serializable
    data class FlattenPage(
        val pageIndex: Int,
        val forPrint: Boolean,
    ) : PdfRequest

    @Serializable
    data class AddText(
        val pageIndex: Int,
        val text: String,
        val x: Float,
        val y: Float,
        val fontSize: Float,
        val font: PdfStandardFont,
        val color: PdfColor,
    ) : PdfRequest

    @Serializable
    data class AddImage(
        val pageIndex: Int,
        val rect: PdfRect,
        val width: Int,
        val height: Int,
        /** R,G,B,A, base64: JSON has no bytes. */
        val rgbaBase64: String,
    ) : PdfRequest

    /** Answered with bytes. */
    @Serializable
    data class Save(
        val options: PdfSaveOptions,
    ) : PdfRequest

    /** The answer to a request that changes pages: whether it worked, and the new page count. */
    @Serializable
    data class Edited(
        val ok: Boolean,
        val pageCount: Int,
    )

    companion object {
        val json: Json =
            Json {
                encodeDefaults = true
                ignoreUnknownKeys = true
            }
    }
}
