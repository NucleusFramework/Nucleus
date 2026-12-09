// Message fields and buffer layouts of the pdfium_glue.mjs protocol.
@file:Suppress("UnsafeCastFromDynamic", "MagicNumber")

package dev.nucleusframework.pdf.worker

import dev.nucleusframework.pdf.PdfRequest
import dev.nucleusframework.pdf.internal.PdfiumEngine
import dev.nucleusframework.pdf.internal.PdfiumOpenException
import dev.nucleusframework.pdf.internal.execute
import dev.nucleusframework.pdf.internal.executeBytes
import dev.nucleusframework.pdfium.PdfiumMemory
import dev.nucleusframework.pdfium.PdfiumWasm
import kotlinx.serialization.json.JsonNull
import kotlin.js.Promise

// The Web Worker behind every web PdfDocument (pdfium_worker.mjs): this module's own js build,
// linked as an executable whose entry point is main() below, so the web runs the same
// PdfiumEngine as JVM, Android and iOS. The page side is pdfium_glue.mjs + PdfDocument.web.kt:
// requests { id, op, args }, answers { id, ok, result } or { id, ok: false, error }.

private external val self: dynamic

/**
 * Entry point of `pdfium_worker.mjs`, not an API: does nothing outside a Web Worker. Loads
 * pdfium.wasm (`pdfium_runtime.mjs` beside it), then serves the page's requests.
 */
public fun main() {
    if (js("typeof WorkerGlobalScope === 'undefined' || !(self instanceof WorkerGlobalScope)") as Boolean) return
    // A dynamic import the consumer's bundler cannot see: the runtime is a file next to this one.
    val importModule: (String) -> Promise<dynamic> = js("new Function('u', 'return import(u)')")
    val config: dynamic =
        js("({ locateFile: function (p) { return p; }, print: function () {}, printErr: function () {} })")
    importModule("./pdfium_runtime.mjs").then { runtime: dynamic ->
        val initialized: Promise<dynamic> = runtime.initPdfium(config)
        initialized.then { module: dynamic ->
            PdfiumWasm.install(module)
            self.onmessage = { event: dynamic -> answer(event.data) }
            self.postMessage(js("({ __ready: true })"))
        }
    }
}

/** The open documents: PdfiumEngine's own registry, so imports find their source by id. */
private val documents: MutableMap<Int, PdfiumEngine> get() = PdfiumEngine.byId

private fun answer(request: dynamic) {
    val id = request.id
    val args = request.args
    val reply: dynamic = js("({})")
    reply.id = id
    val transfer = ArrayList<dynamic>()
    try {
        reply.result = handle(request.op as String, args, transfer)
        reply.ok = true
    } catch (
        @Suppress("TooGenericExceptionCaught") e: Throwable,
    ) {
        reply.ok = false
        reply.error = e.message ?: e.toString()
    }
    self.postMessage(reply, transfer.toTypedArray())
}

private fun handle(
    op: String,
    args: dynamic,
    transfer: MutableList<dynamic>,
): dynamic {
    if (op == "open") return open(args)
    if (op == "create") return describe(PdfiumEngine.create())
    val document = documents[args.doc as Int]
    val pageIndex = (args.pageIndex ?: 0) as Int
    return when (op) {
        "close" -> {
            documents[args.doc as Int]?.close() // removes itself from the registry
            js("({})")
        }
        "pageSize" -> pageSize(document, pageIndex)
        "render" -> render(document ?: throw IllegalStateException("the PDF document is closed"), args, transfer)
        "text" -> obj("text", document?.pageText(pageIndex) ?: "")
        "layout" -> layout(document, pageIndex, transfer)
        "links" -> links(document, pageIndex, transfer)
        "call" -> {
            val request = PdfRequest.json.decodeFromString(PdfRequest.serializer(), args.json as String)
            obj("json", (document?.execute(request) ?: JsonNull).toString())
        }
        "callBytes" -> {
            val request = PdfRequest.json.decodeFromString(PdfRequest.serializer(), args.json as String)
            val bytes = document?.executeBytes(request)
            val buffer = bytes?.asDynamic()?.buffer
            if (buffer != null) transfer.add(buffer)
            obj("bytes", buffer)
        }
        else -> throw IllegalArgumentException("unknown op: $op")
    }
}

private fun open(args: dynamic): dynamic {
    val bytes = js("new Int8Array(args.buffer)").unsafeCast<ByteArray>()
    val engine =
        try {
            PdfiumEngine.open(bytes, args.password as String?)
        } catch (
            @Suppress("SwallowedException") e: PdfiumOpenException,
        ) {
            // PdfDocument.web.kt maps the code back to the exceptions of the other platforms.
            throw IllegalStateException("PDFium refused to open document (err=${e.code})")
        }
    return describe(engine)
}

private fun describe(engine: PdfiumEngine): dynamic {
    val result = obj("doc", engine.id)
    result.pageCount = engine.pageCount
    result.title = engine.metadata.title
    result.author = engine.metadata.author
    result.subject = engine.metadata.subject
    result.keywords = engine.metadata.keywords
    result.creator = engine.metadata.creator
    result.producer = engine.metadata.producer
    return result
}

private fun pageSize(
    document: PdfiumEngine?,
    pageIndex: Int,
): dynamic {
    val size = document?.pageSize(pageIndex)
    val result = obj("widthPoints", size?.widthPoints ?: 0f)
    result.heightPoints = size?.heightPoints ?: 0f
    return result
}

private const val FPDF_ANNOT = 0x01
private const val FPDF_REVERSE_BYTE_ORDER = 0x10

private fun render(
    document: PdfiumEngine,
    args: dynamic,
    transfer: MutableList<dynamic>,
): dynamic {
    val w = args.w as Int
    val h = args.h as Int
    val flags = args.flags as Int
    require(w > 0 && h > 0 && w.toLong() * h * 4 <= Int.MAX_VALUE) { "invalid bitmap size ${w}x$h" }
    val size = w * h * 4
    val pixels = PdfiumMemory.alloc(size)
    check(pixels != 0L) { "out of memory for a ${w}x$h bitmap" }
    try {
        val annotations = flags and FPDF_ANNOT != 0
        val rgba = flags and FPDF_REVERSE_BYTE_ORDER != 0
        check(document.render(args.pageIndex as Int, pixels, w, h, w * 4, annotations, rgba)) {
            "PDFium could not render page ${args.pageIndex}"
        }
        // A ByteArray is an Int8Array of its own buffer here: that buffer is transferred.
        val out = ByteArray(size)
        PdfiumMemory.read(pixels, out)
        val buffer = out.asDynamic().buffer
        transfer.add(buffer)
        return obj("pixels", buffer)
    } finally {
        PdfiumMemory.free(pixels)
    }
}

private fun layout(
    document: PdfiumEngine?,
    pageIndex: Int,
    transfer: MutableList<dynamic>,
): dynamic {
    val layout = document?.pageTextLayout(pageIndex)
    val result = obj("widthPoints", layout?.pageSize?.widthPoints ?: 0f)
    result.heightPoints = layout?.pageSize?.heightPoints ?: 0f
    // FloatArray / IntArray are Float32Array / Int32Array here: sent as they are.
    val rectBoxes = layout?.rectBoxes ?: FloatArray(0)
    val charCodepoints = layout?.charCodepoints ?: IntArray(0)
    val charBoxes = layout?.charBoxes ?: FloatArray(0)
    result.rectBoxes = rectBoxes
    result.rectTexts = layout?.rectTexts ?: emptyArray<String>()
    result.charCodepoints = charCodepoints
    result.charBoxes = charBoxes
    if (layout != null && layout !== dev.nucleusframework.pdf.PageTextLayout.Empty) {
        transfer.add(rectBoxes.asDynamic().buffer)
        transfer.add(charCodepoints.asDynamic().buffer)
        transfer.add(charBoxes.asDynamic().buffer)
    }
    return result
}

private fun links(
    document: PdfiumEngine?,
    pageIndex: Int,
    transfer: MutableList<dynamic>,
): dynamic {
    val size = document?.pageSize(pageIndex)
    val (annotations, web) =
        document?.rawPageLinks(pageIndex)
            ?: (emptyList<dev.nucleusframework.pdf.PdfLink>() to emptyList())
    val all = annotations + web
    val boxes = FloatArray(all.size * 4)
    val destPages = IntArray(all.size)
    val uris = arrayOfNulls<String>(all.size)
    all.forEachIndexed { i, link ->
        boxes[i * 4] = link.left
        boxes[i * 4 + 1] = link.bottom
        boxes[i * 4 + 2] = link.right
        boxes[i * 4 + 3] = link.top
        destPages[i] = link.destPageIndex
        uris[i] = link.uri
    }
    val result = obj("widthPoints", size?.widthPoints ?: 0f)
    result.heightPoints = size?.heightPoints ?: 0f
    result.annotCount = annotations.size
    result.boxes = boxes
    result.uris = uris
    result.destPages = destPages
    transfer.add(boxes.asDynamic().buffer)
    transfer.add(destPages.asDynamic().buffer)
    return result
}

private fun obj(
    key: String,
    value: Any?,
): dynamic {
    val o: dynamic = js("({})")
    o[key] = value
    return o
}
