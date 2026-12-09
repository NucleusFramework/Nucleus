package dev.nucleusframework.pdf.bench

import dev.nucleusframework.pdf.ColoredPdf
import dev.nucleusframework.pdf.DirectPdfBackend
import dev.nucleusframework.pdf.InternalNucleusPdfApi
import dev.nucleusframework.pdf.PdfRequest
import dev.nucleusframework.pdf.PdfiumDispatcher
import dev.nucleusframework.pdf.RenderQuality
import dev.nucleusframework.pdf.internal.PdfiumEngine
import dev.nucleusframework.pdf.internal.annotations
import dev.nucleusframework.pdf.internal.execute
import dev.nucleusframework.pdf.internal.info
import dev.nucleusframework.pdf.internal.outline
import dev.nucleusframework.pdf.internal.run
import dev.nucleusframework.pdf.internal.search
import dev.nucleusframework.pdf.openPdfDocument
import dev.nucleusframework.pdf.renderPageInto
import dev.nucleusframework.pdfium.FPDFBitmap_BGRA
import dev.nucleusframework.pdfium.FPDFBitmap_CreateEx
import dev.nucleusframework.pdfium.FPDFBitmap_Destroy
import dev.nucleusframework.pdfium.FPDFBitmap_FillRect
import dev.nucleusframework.pdfium.FPDF_ANNOT
import dev.nucleusframework.pdfium.FPDF_RenderPageBitmap
import dev.nucleusframework.pdfium.PdfiumMemory
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.test.Test

/**
 * Where the time goes, per operation and per layer: PDFium called directly (`raw`), the shared
 * engine (`engine`, what every platform runs) and the public API (`api`, the dispatcher hop and
 * the result's conversion). Off by default: `-PpdfBench=<file.pdf>` (or `fixture`) turns it on,
 * `-PpdfBenchJfr=<file.jfr>` records a JFR profile of the run. Prints a table; asserts nothing.
 */
@OptIn(InternalNucleusPdfApi::class)
class PdfBenchmarkTest {
    private val source = System.getProperty("nucleus.pdf.bench")?.ifEmpty { null }
    private val rounds = System.getProperty("nucleus.pdf.bench.rounds")?.ifEmpty { null }?.toInt() ?: 5

    @Test
    fun benchmark() {
        val source = source ?: return
        val bytes = if (source == "fixture") ColoredPdf(1, 40).bytes else File(source).readBytes()
        runBlocking {
            val doc = openPdfDocument(bytes)
            val engine = (doc.backend as DirectPdfBackend).engine
            val pages = (0 until minOf(doc.pageCount, 12)).toList()
            println("[bench] ${File(source).name}: ${doc.pageCount} pages, ${bytes.size / 1024} KiB, $rounds rounds")
            val results = ArrayList<Pair<String, Double>>()

            suspend fun measure(
                name: String,
                block: suspend (Int) -> Unit,
            ) {
                repeat(2) { for (p in pages) block(p) } // warm-up: JIT, page cache
                val samples = ArrayList<Long>()
                repeat(rounds) {
                    for (p in pages) {
                        val start = System.nanoTime()
                        block(p)
                        samples += System.nanoTime() - start
                    }
                }
                samples.sort()
                val median = samples[samples.size / 2] / 1000.0
                results += name to median
                println(
                    "[bench] %-28s %10.1f µs (p90 %.1f)".format(
                        name,
                        median,
                        samples[samples.size * 9 / 10] / 1000.0,
                    ),
                )
            }

            suspend fun <T> onPdfium(block: () -> T): T = withContext(PdfiumDispatcher) { block() }

            val (w, h) = 1240 to 1754
            measure("open+close api") { openPdfDocument(bytes).close() }
            measure("open+close engine") { onPdfium { PdfiumEngine.open(bytes, null).close() } }
            measure("pageSize api") { doc.pageSize(it) }
            measure("pageSize engine") { p -> onPdfium { engine.pageSize(p) } }
            measure("render raw") { p -> onPdfium { rawRender(engine, p, w, h) } }
            measure("render engine") { p ->
                onPdfium {
                    val px = PdfiumMemory.alloc(w * h * 4)
                    engine.render(p, px, w, h, w * 4, annotations = true, rgba = false)
                    PdfiumMemory.free(px)
                }
            }
            val reused = PdfiumMemory.alloc(w * h * 4)
            measure("render engine reused buf") { p ->
                onPdfium { engine.render(p, reused, w, h, w * 4, annotations = true, rgba = false) }
            }
            measure("alloc+free only") { onPdfium { PdfiumMemory.free(PdfiumMemory.alloc(w * h * 4)) } }
            measure("alloc+fill+free") {
                onPdfium {
                    val px = PdfiumMemory.alloc(w * h * 4)
                    PdfiumMemory.fill(px, 255, w * h * 4)
                    PdfiumMemory.free(px)
                }
            }
            measure("ByteArray+copy") { onPdfium { PdfiumMemory.read(reused, ByteArray(w * h * 4)) } }
            measure("render api into") { p ->
                doc.renderPageInto(p, w, h, RenderQuality.FULL) { draw ->
                    val px = PdfiumMemory.alloc(w * h * 4)
                    draw(px, w * 4, false).also { PdfiumMemory.free(px) }
                }
            }
            measure("render full (cold page)") { p ->
                onPdfium { engine.invalidatePage(p) }
                doc.renderPageInto(p, w, h, RenderQuality.FULL) { draw ->
                    val px = PdfiumMemory.alloc(w * h * 4)
                    draw(px, w * 4, false).also { PdfiumMemory.free(px) }
                }
            }
            measure("render preview+full (cold)") { p ->
                onPdfium { engine.invalidatePage(p) }
                doc.renderPageInto(p, w / 4, h / 4, RenderQuality.PREVIEW) { draw ->
                    val px = PdfiumMemory.alloc(w * h * 4)
                    draw(px, w, false).also { PdfiumMemory.free(px) }
                }
                doc.renderPageInto(p, w, h, RenderQuality.FULL) { draw ->
                    val px = PdfiumMemory.alloc(w * h * 4)
                    draw(px, w * 4, false).also { PdfiumMemory.free(px) }
                }
            }
            measure("render preview only (cold)") { p ->
                onPdfium { engine.invalidatePage(p) }
                doc.renderPageInto(p, w / 4, h / 4, RenderQuality.PREVIEW) { draw ->
                    val px = PdfiumMemory.alloc(w * h * 4)
                    draw(px, w, false).also { PdfiumMemory.free(px) }
                }
            }
            for ((label, flags) in listOf("smooth" to 0, "nosmooth" to (0x1000 or 0x2000 or 0x4000))) {
                for (div in listOf(1, 4)) {
                    measure("raw cold /$div $label") { p ->
                        onPdfium {
                            engine.invalidatePage(p)
                            val page = engine.page(p)!!
                            val ww = w / div
                            val hh = h / div
                            val px = PdfiumMemory.alloc(ww * hh * 4)
                            val bitmap = FPDFBitmap_CreateEx(ww, hh, FPDFBitmap_BGRA, px, ww * 4)
                            FPDFBitmap_FillRect(bitmap, 0, 0, ww, hh, 0xFFFFFFFFL)
                            FPDF_RenderPageBitmap(bitmap, page.handle, 0, 0, ww, hh, 0, flags)
                            FPDFBitmap_Destroy(bitmap)
                            PdfiumMemory.free(px)
                        }
                    }
                }
            }
            measure("render same page twice") { p ->
                repeat(2) {
                    doc.renderPageInto(p, w, h, RenderQuality.FULL) { draw ->
                        val px = PdfiumMemory.alloc(w * h * 4)
                        draw(px, w * 4, false).also { PdfiumMemory.free(px) }
                    }
                }
            }
            measure("render api bitmap") { doc.renderPage(it, w, h) }
            measure("pageText api") { doc.pageText(it) }
            measure("pageText engine") { p -> onPdfium { engine.pageText(p) } }
            measure("pageTextLayout api") { doc.pageTextLayout(it) }
            measure("pageTextLayout engine") { p -> onPdfium { engine.pageTextLayout(p) } }
            measure("pageLinks api") { doc.pageLinks(it) }
            measure("annotations api") { doc.annotations(it) }
            measure("annotations engine") { p -> onPdfium { engine.annotations(p) } }
            measure("annotations engine run") { p -> onPdfium { engine.run(PdfRequest.Annotations(p)) } }
            measure("annotations engine json") { p -> onPdfium { engine.execute(PdfRequest.Annotations(p)) } }
            measure("search api") { p -> doc.search("the", pages = p..p) }
            measure("search engine") { p -> onPdfium { engine.search("the", false, false, p, p, 10_000) } }
            measure("search engine json") { p ->
                onPdfium { engine.execute(PdfRequest.Search("the", false, false, p, p, 10_000)) }
            }
            measure("outline api") { doc.outline() }
            measure("outline engine") { onPdfium { engine.outline() } }
            measure("info api") { doc.info() }
            measure("info engine") { onPdfium { engine.info() } }
            doc.close()
        }
    }

    /** The least a render can do: a white bitmap over memory of our own, page and form layer drawn. */
    private fun rawRender(
        engine: PdfiumEngine,
        pageIndex: Int,
        w: Int,
        h: Int,
    ) {
        val page = engine.page(pageIndex) ?: return
        val px = PdfiumMemory.alloc(w * h * 4)
        val bitmap = FPDFBitmap_CreateEx(w, h, FPDFBitmap_BGRA, px, w * 4)
        FPDFBitmap_FillRect(bitmap, 0, 0, w, h, 0xFFFFFFFFL)
        FPDF_RenderPageBitmap(bitmap, page.handle, 0, 0, w, h, 0, FPDF_ANNOT)
        FPDFBitmap_Destroy(bitmap)
        PdfiumMemory.free(px)
    }
}
