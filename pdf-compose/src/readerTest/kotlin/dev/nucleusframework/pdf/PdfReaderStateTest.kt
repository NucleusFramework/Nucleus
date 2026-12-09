package dev.nucleusframework.pdf

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * [PdfReaderState] over real documents (JVM, iOS and the web): what the reader composables rely
 * on while documents are opened, replaced and disposed under them. Pixels are checked against
 * the document's content ([ColoredPdf]). The document API itself is tested in :pdf.
 */
class PdfReaderStateTest {
    private fun torture(block: suspend () -> Unit) =
        runTest(timeout = 10.minutes) {
            withContext(Dispatchers.Default) { block() }
        }

    @Test
    fun theStateReportsAnInvalidDocument() =
        runTest {
            val state = PdfReaderState()
            state.open("definitely not a pdf".encodeToByteArray())
            assertIs<PdfError.InvalidFormat>(state.error)
            assertEquals(0, state.pageCount)
            state.open(TestPdf.bytes)
            assertNull(state.error)
            assertEquals(2, state.pageCount)
            state.dispose()
        }

    /**
     * The reader composables call [PdfReaderState] from `LaunchedEffect`s with no error handling:
     * anything it throws while a document is being replaced takes the composition down.
     */
    @Test
    fun theStateNeverThrowsWhileItsDocumentIsReplaced() =
        torture {
            val random = Torture.random("state-replace")
            val a = ColoredPdf(id = 2, pageCount = 4)
            val b = ColoredPdf(id = 3, pageCount = 2)
            val candidates = (0 until 4).map { 2 to it } + (0 until 2).map { 3 to it }
            val state = PdfReaderState()
            state.open(a.bytes)
            try {
                coroutineScope {
                    val readers =
                        (0 until 8).map { worker ->
                            val workerRandom = Random(random.nextLong())
                            launch {
                                repeat(Torture.iterations(60)) { step ->
                                    val page = workerRandom.nextInt(-1, 5)
                                    val context = "worker $worker step $step page $page"
                                    try {
                                        when (workerRandom.nextInt(6)) {
                                            0 ->
                                                state.renderPage(page, 12, 12)?.let {
                                                    assertNotNull(
                                                        coloredPageOf(it, candidates),
                                                        "$context: foreign pixels",
                                                    )
                                                }
                                            1 ->
                                                state.renderThumbnail(page, 8, 8)?.let {
                                                    assertNotNull(
                                                        coloredPageOf(it, candidates),
                                                        "$context: foreign thumbnail",
                                                    )
                                                }
                                            2 -> state.pageText(page)
                                            3 -> state.pageTextLayout(page)
                                            4 -> state.pageLinks(page)
                                            else -> state.prefetch(page, 10)
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        fail("$context: PdfReaderState threw $e", e)
                                    }
                                }
                            }
                        }
                    repeat(Torture.iterations(30)) {
                        state.open(if (random.nextBoolean()) a.bytes else b.bytes)
                        yield()
                    }
                    readers.forEach { it.join() }
                }
            } finally {
                state.dispose()
            }
        }

    @Test
    fun disposeRacesOpenAndEverythingAfterwardsAnswersNothing() =
        torture {
            val random = Torture.random("dispose-race")
            val pdf = ColoredPdf(id = 5, pageCount = 2)
            repeat(Torture.iterations(40)) { round ->
                val state = PdfReaderState()
                coroutineScope {
                    val opening = launch { state.open(pdf.bytes) }
                    val rendering = launch { repeat(5) { state.renderPage(0, 10, 10) } }
                    delay(random.nextLong(0, 3))
                    state.dispose()
                    opening.join()
                    rendering.join()
                }
                // A disposed state keeps no document: give the disposal time to land, then probe.
                withTimeout(10.seconds) {
                    while (state.renderPage(0, 10, 10) != null) delay(5)
                }
                assertNull(state.pageLinks(0), "round $round")
                assertNull(state.pageTextLayout(0), "round $round")
                assertEquals("", state.pageText(0), "round $round")
            }
        }

    @Test
    fun hostileArgumentsAnswerNothing() =
        torture {
            val pdf = ColoredPdf(id = 6, pageCount = 2)
            val state = PdfReaderState()
            state.open(pdf.bytes)
            try {
                for (page in listOf(Int.MIN_VALUE, -2, -1, 2, 3, 1_000_000, Int.MAX_VALUE)) {
                    assertNull(state.renderPage(page, 10, 10), "page $page")
                    assertNull(state.renderThumbnail(page, 10, 10), "page $page")
                    assertNull(state.pageSize(page)?.takeIf { it.widthPoints > 0f }, "page $page")
                }
                for ((w, h) in listOf(0 to 10, 10 to 0, -1 to 10, 10 to -1, Int.MIN_VALUE to 1)) {
                    assertNull(state.renderPage(0, w, h), "$w x $h")
                    assertNull(state.renderThumbnail(0, w, h), "$w x $h")
                    state.prefetch(0, w)
                }
                assertColoredPage(assertNotNull(state.renderPage(1, 20, 20)), 6, 1, 20, 20, "page 1")
            } finally {
                state.dispose()
            }
        }

    @Test
    fun anEncryptedDocumentAsksForItsPassword() =
        torture {
            val state = PdfReaderState()
            state.open(EncryptedPdf.bytes)
            assertIs<PdfError.PasswordRequired>(state.error)
            state.open(EncryptedPdf.bytes, "wrong")
            assertIs<PdfError.PasswordRequired>(state.error)
            state.open(EncryptedPdf.bytes, EncryptedPdf.PASSWORD)
            assertNull(state.error)
            assertEquals(1, state.pageCount)
            state.dispose()
        }
}
