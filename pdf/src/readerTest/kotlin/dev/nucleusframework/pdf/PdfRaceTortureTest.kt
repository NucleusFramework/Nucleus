package dev.nucleusframework.pdf

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Races on the shared PDFium path (JVM and iOS), on real threads (`Dispatchers.Default`): many
 * documents at once, closes and reopens under load, cancellation storms, dispose racing open,
 * hostile arguments. Every answer is checked against the document's content (page colors,
 * texts, links of [ColoredPdf]), never against the library's own bookkeeping.
 */
class PdfRaceTortureTest {
    private fun torture(block: suspend () -> Unit) =
        runTest(timeout = 10.minutes) {
            withContext(Dispatchers.Default) { block() }
        }

    @Test
    fun concurrentDocumentsAnswerWithTheirOwnContent() =
        torture {
            val random = Torture.random("concurrent-documents")
            val corpus = (0 until 6).map { ColoredPdf(id = it, pageCount = 2 + it % 4) }
            val docs = corpus.map { openPdfDocument(it.bytes, null) }
            try {
                coroutineScope {
                    repeat(16) { worker ->
                        val workerRandom = Random(random.nextLong())
                        launch {
                            repeat(Torture.iterations(40)) { step ->
                                val which = workerRandom.nextInt(docs.size)
                                val pdf = corpus[which]
                                val doc = docs[which]
                                val page = workerRandom.nextInt(pdf.pageCount)
                                val context = "worker $worker step $step doc ${pdf.id} page $page"
                                when (workerRandom.nextInt(5)) {
                                    0 -> {
                                        val w = 1 + workerRandom.nextInt(64)
                                        val h = 1 + workerRandom.nextInt(64)
                                        val quality = RenderQuality.entries.random(workerRandom)
                                        assertColoredPage(
                                            assertNotNull(doc.renderPage(page, w, h, quality)),
                                            pdf.id,
                                            page,
                                            w,
                                            h,
                                            context,
                                        )
                                    }
                                    1 -> assertTrue(ColoredPdf.text(pdf.id, page) in doc.pageText(page), context)
                                    2 ->
                                        assertEquals(
                                            PageSize(
                                                ColoredPdf.width(page).toFloat(),
                                                ColoredPdf.height(page).toFloat(),
                                            ),
                                            doc.pageSize(page),
                                            context,
                                        )
                                    3 -> {
                                        val layout = doc.pageTextLayout(page)
                                        val text =
                                            (0 until layout.charCount)
                                                .map {
                                                    layout
                                                        .codepoint(
                                                            it,
                                                        ).toChar()
                                                }.joinToString("")
                                        assertTrue(ColoredPdf.text(pdf.id, page) in text, "$context: '$text'")
                                    }
                                    else -> {
                                        val link = doc.pageLinks(page).links.single()
                                        if (page % 2 == 0) {
                                            assertEquals((page + 1) % pdf.pageCount, link.destPageIndex, context)
                                        } else {
                                            assertEquals(ColoredPdf.uri(pdf.id, page), link.uri, context)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                docs.forEach { it.close() }
            }
        }

    @Test
    fun closingADocumentRacesEveryOperation() =
        torture {
            val random = Torture.random("close-race")
            val pdf = ColoredPdf(id = 1, pageCount = 3)
            repeat(Torture.iterations(60)) { round ->
                val doc = openPdfDocument(pdf.bytes, null)
                coroutineScope {
                    val ops =
                        (0 until 12).map { op ->
                            async {
                                val page = random.nextInt(pdf.pageCount)
                                when (op % 5) {
                                    // A render racing close answers null, never throws.
                                    0 ->
                                        doc.renderPage(page, 16, 16, RenderQuality.FULL)?.let {
                                            assertColoredPage(it, pdf.id, page, 16, 16, "round $round")
                                        }
                                    1 ->
                                        doc.pageText(page).let {
                                            assertTrue(
                                                it.isEmpty() || ColoredPdf.text(1, page) in it,
                                            )
                                        }
                                    2 -> doc.pageLinks(page).links.let { assertTrue(it.size <= 1) }
                                    3 ->
                                        doc.pageTextLayout(page).let {
                                            assertTrue(
                                                it.charCount == 0 || it.pageIndex == page,
                                            )
                                        }
                                    else -> doc.pageSize(page)
                                }
                            }
                        }
                    delay(random.nextLong(0, 3))
                    doc.close()
                    if (random.nextBoolean()) doc.close() // Closing twice is harmless.
                    ops.awaitAll()
                }
                // Everything after close answers empty.
                assertNull(doc.renderPage(0, 8, 8, RenderQuality.FULL))
                assertEquals("", doc.pageText(0))
                assertEquals(PageSize(0f, 0f), doc.pageSize(0))
                assertTrue(doc.pageLinks(0).links.isEmpty())
            }
        }

    @Test
    fun cancellationStormsLeaveThePdfiumThreadUsable() =
        torture {
            val random = Torture.random("cancellation")
            val pdf = ColoredPdf(id = 4, pageCount = 3)
            val doc = openPdfDocument(pdf.bytes, null)
            try {
                repeat(Torture.iterations(40)) {
                    coroutineScope {
                        val jobs =
                            (0 until 10).map { op ->
                                launch {
                                    when (op % 4) {
                                        0 -> doc.renderPage(op % 3, 200, 200, RenderQuality.FULL)
                                        1 -> doc.pageTextLayout(op % 3)
                                        2 -> openPdfDocument(pdf.bytes, null).close()
                                        else -> doc.pageLinks(op % 3)
                                    }
                                }
                            }
                        delay(random.nextLong(0, 2))
                        jobs.filter { random.nextBoolean() }.forEach { it.cancel() }
                    }
                }
                // The serial dispatcher must not be wedged by what was cancelled.
                withTimeout(10.seconds) {
                    assertColoredPage(
                        assertNotNull(doc.renderPage(2, 20, 20, RenderQuality.FULL)),
                        4,
                        2,
                        20,
                        20,
                        "after the storm",
                    )
                }
            } finally {
                doc.close()
            }
        }

    @Test
    fun hostileArgumentsNeverReachPdfiumUnchecked() =
        torture {
            val random = Torture.random("hostile-arguments")
            val pdf = ColoredPdf(id = 6, pageCount = 2)
            val doc = openPdfDocument(pdf.bytes, null)
            try {
                val pages = listOf(Int.MIN_VALUE, -2, -1, 2, 3, 1_000_000, Int.MAX_VALUE)
                for (page in pages) {
                    assertEquals(PageSize(0f, 0f), doc.pageSize(page), "page $page")
                    assertEquals("", doc.pageText(page), "page $page")
                    assertEquals(0, doc.pageTextLayout(page).charCount, "page $page")
                    assertTrue(doc.pageLinks(page).links.isEmpty(), "page $page")
                }
                for ((w, h) in listOf(0 to 10, 10 to 0, -1 to 10, 10 to -1, Int.MIN_VALUE to 1, 65536 to 65536)) {
                    assertNull(doc.renderPage(0, w, h), "$w x $h")
                }
                // Extreme but valid shapes render the page's own fill.
                for ((w, h) in listOf(1 to 1, 1 to 4096, 4096 to 1, 3 to 2)) {
                    assertColoredPage(assertNotNull(doc.renderPage(1, w, h, RenderQuality.FULL)), 6, 1, w, h, "$w x $h")
                }
                // Hostile passwords on an unencrypted document are ignored.
                repeat(Torture.iterations(20)) {
                    val password =
                        buildString {
                            repeat(random.nextInt(0, 300)) { append(random.nextInt(0, 0x10000).toChar()) }
                        }
                    openPdfDocument(pdf.bytes, password).close()
                }
                openPdfDocument(pdf.bytes, "x".repeat(100_000)).close()
            } finally {
                doc.close()
            }
        }

    @Test
    fun anEncryptedDocumentNeedsItsPassword() =
        torture {
            val random = Torture.random("password")
            assertFailsWith<PdfPasswordException> { openPdfDocument(EncryptedPdf.bytes, null) }
            assertFailsWith<PdfPasswordException> { openPdfDocument(EncryptedPdf.bytes, "") }
            repeat(Torture.iterations(20)) {
                val last = random.nextInt(0, 0x10000).toChar()
                val wrong = EncryptedPdf.PASSWORD.dropLast(1) + last
                // A standard handler up to R4 compares Latin-1 bytes: PDFium narrows a character to
                // its low byte, so U+xx74 opens a document whose password ends in 't' (0x74).
                if (last.code and 0xFF != EncryptedPdf.PASSWORD.last().code) {
                    assertFailsWith<PdfPasswordException> { openPdfDocument(EncryptedPdf.bytes, wrong) }
                }
            }
            val doc = openPdfDocument(EncryptedPdf.bytes, EncryptedPdf.PASSWORD)
            try {
                assertEquals(1, doc.pageCount)
                val (red, green, blue) = rgb(assertNotNull(doc.renderPage(0, 20, 20, RenderQuality.FULL)).argb(10, 10))
                // Core Graphics wrote the blue in a calibrated (ICC) space: PDFium renders it (4, 51, 255).
                assertTrue(blue > 242 && red < 26 && green < 77, "pixel ($red, $green, $blue)")
            } finally {
                doc.close()
            }
        }
}
