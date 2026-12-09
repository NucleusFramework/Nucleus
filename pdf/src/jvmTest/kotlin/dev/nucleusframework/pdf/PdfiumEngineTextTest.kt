package dev.nucleusframework.pdf

import dev.nucleusframework.pdf.internal.PdfiumEngine
import dev.nucleusframework.pdf.internal.PdfiumOpenException
import dev.nucleusframework.pdfium.FPDFText_GetBoundedText
import dev.nucleusframework.pdfium.PdfiumMemory
import dev.nucleusframework.pdfium.readUtf16
import dev.nucleusframework.pdfium.withAlloc
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `PageTextLayout.text(i)` is built in Kotlin from the characters the layout already read, with
 * PDFium's own `GetTextByRect` rule, instead of one `FPDFText_GetBoundedText` per rect (a walk
 * of the whole page each): this checks both agree, rect by rect, on the fixtures, on fuzzed
 * documents, and on `-PpdfBench=<file.pdf>` when given.
 */
class PdfiumEngineTextTest {
    @Test
    fun rectTextsMatchPdfiumOnFixtures() =
        check(listOf(TestPdf.bytes, NonBmpPdf.bytes, FeaturesPdf.bytes, ColoredPdf(3, 5).bytes))

    @Test
    fun rectTextsMatchPdfiumOnFuzzedDocuments() {
        val fuzzer = PdfFuzzer(Random(seed))
        check(List(300) { fuzzer.next().second })
    }

    @Test
    fun rectTextsMatchPdfiumOnABenchmarkFile() {
        val file = System.getProperty("nucleus.pdf.bench")?.ifEmpty { null }?.takeIf { it != "fixture" } ?: return
        check(listOf(File(file).readBytes()), maxPages = 60)
    }

    private fun check(
        documents: List<ByteArray>,
        maxPages: Int = 20,
    ) = runBlocking {
        withContext(PdfiumDispatcher) {
            var rects = 0
            for (bytes in documents) {
                val engine =
                    try {
                        PdfiumEngine.open(bytes, null)
                    } catch (_: PdfiumOpenException) {
                        continue
                    }
                try {
                    for (pageIndex in 0 until minOf(engine.pageCount, maxPages)) {
                        val layout = engine.pageTextLayout(pageIndex)
                        val text = engine.page(pageIndex)?.let(engine::textPage) ?: continue
                        for (i in 0 until layout.rectCount) {
                            val expected =
                                boundedText(text, layout.left(i), layout.top(i), layout.right(i), layout.bottom(i))
                            assertEquals(expected, layout.text(i), "page $pageIndex rect $i")
                            rects++
                        }
                    }
                } finally {
                    engine.close()
                }
            }
            assertTrue(rects > 0, "no rect checked")
        }
    }

    /** PDFium's answer, in full: the length call counts wide characters, so a pair takes two units. */
    private fun boundedText(
        text: Long,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): String {
        val (l, t, r, b) = listOf(left, top, right, bottom).map(Float::toDouble)
        val length = FPDFText_GetBoundedText(text, l, t, r, b, 0L, 0)
        if (length <= 0) return ""
        val capacity = length * 2 + 1
        return PdfiumMemory.withAlloc(capacity * 2) { units ->
            val written = FPDFText_GetBoundedText(text, l, t, r, b, units, capacity)
            PdfiumMemory.readUtf16(units, written).removeSuffix("\u0000")
        }
    }

    private companion object {
        val seed: Long = System.getProperty("nucleus.pdf.torture.seed")?.ifEmpty { null }?.toLong() ?: 7L
    }
}
