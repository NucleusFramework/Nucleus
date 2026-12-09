package dev.nucleusframework.pdf

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64

/**
 * An operation of [PdfDocument] beyond rendering and text: one shape for every platform. JVM,
 * Android and iOS run it on the PDFium dispatcher and get the typed result back as it is; only
 * the web serializes: it sends the request, as JSON, to the worker, which runs the same code
 * (`PdfiumEngine.execute`) and answers with the result as JSON ([resultSerializer]).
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
    class AddImage(
        val pageIndex: Int,
        val rect: PdfRect,
        val width: Int,
        val height: Int,
        /** R,G,B,A; base64 only when sent to the web's worker (JSON has no bytes). */
        @Serializable(with = Base64Bytes::class) val rgba: ByteArray,
    ) : PdfRequest {
        override fun toString(): String = "AddImage(pageIndex=$pageIndex, rect=$rect, ${width}x$height)"
    }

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

/** A byte array as a base64 string, the shape JSON can carry. */
private object Base64Bytes : KSerializer<ByteArray> {
    override val descriptor = PrimitiveSerialDescriptor("dev.nucleusframework.pdf.Base64Bytes", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: ByteArray,
    ) = encoder.encodeString(Base64.encode(value))

    override fun deserialize(decoder: Decoder): ByteArray = Base64.decode(decoder.decodeString())
}

/**
 * The shape of [request]'s result, for the web's JSON answers (the other platforms never
 * serialize it). Page edits answer with a [PdfRequest.Edited].
 */
@Suppress("UNCHECKED_CAST", "CyclomaticComplexMethod") // One branch per request type.
internal fun PdfRequest.resultSerializer(): KSerializer<Any?> =
    when (this) {
        PdfRequest.Info -> PdfDocumentInfo.serializer()
        PdfRequest.Outline -> ListSerializer(PdfBookmark.serializer())
        is PdfRequest.PageLabel -> String.serializer().nullable
        is PdfRequest.Search -> ListSerializer(PdfSearchMatch.serializer())
        PdfRequest.Attachments -> ListSerializer(PdfAttachment.serializer())
        PdfRequest.Signatures -> ListSerializer(PdfSignature.serializer())
        is PdfRequest.PageRotation, is PdfRequest.AddAnnotation -> Int.serializer()
        is PdfRequest.Annotations -> ListSerializer(PdfAnnotation.serializer())
        is PdfRequest.UpdateAnnotation,
        is PdfRequest.RemoveAnnotation,
        is PdfRequest.SetFormFieldText,
        is PdfRequest.SetFormFieldChecked,
        is PdfRequest.SelectFormFieldOption,
        -> Boolean.serializer()
        is PdfRequest.FormEvent -> PdfFormEventResult.serializer()
        is PdfRequest.RotatePage,
        is PdfRequest.DeletePage,
        is PdfRequest.InsertBlankPage,
        is PdfRequest.MovePages,
        is PdfRequest.ImportPages,
        is PdfRequest.FlattenPage,
        is PdfRequest.AddText,
        is PdfRequest.AddImage,
        -> PdfRequest.Edited.serializer()
        is PdfRequest.AttachmentBytes, is PdfRequest.Save -> throw IllegalArgumentException("$this answers with bytes")
    } as KSerializer<Any?>
