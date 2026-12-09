package dev.nucleusframework.pdf

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What [PdfReader], [PdfPage] and [PdfOutline] drive through [PdfReaderState] beyond reading:
 * search, the outline, page requests, form input, edits and save, and the page revisions that
 * make an edited page render again.
 */
class PdfReaderStateFeaturesTest {
    @Test
    fun searchesAndWalksTheMatches() =
        runTest {
            val state = PdfReaderState()
            state.open(FeaturesPdf.bytes)
            assertEquals(listOf("Chapter 1", "Chapter 2"), state.outline.map { it.title })
            val matches = state.search("target")
            assertEquals(listOf(0, 0, 1), matches.map { it.pageIndex })
            assertEquals(0, state.currentSearchResult)
            assertEquals(0, state.requestedPage)
            state.onPageRequestHandled()
            state.nextSearchResult()
            state.nextSearchResult()
            assertEquals(2, state.currentSearchResult)
            assertEquals(1, state.requestedPage)
            assertEquals(0, state.nextSearchResult()?.pageIndex)
            assertEquals(2, state.previousSearchResult()?.let { state.currentSearchResult })
            state.clearSearch()
            assertEquals(-1, state.currentSearchResult)
            state.open(TestPdf.bytes)
            assertTrue(state.outline.isEmpty())
            state.dispose()
        }

    @Test
    fun formInputRedrawsThePageAndMarksTheDocumentModified() =
        runTest {
            val state = PdfReaderState()
            state.open(FeaturesPdf.bytes)
            assertEquals(3, state.formWidgets(0).size)
            val before = state.pageRevision(0)
            state.formEvent(0, PdfFormEvent.MouseDown(170f, 610f))
            state.formEvent(0, PdfFormEvent.MouseUp(170f, 610f))
            assertEquals(0 to 0, state.focusedFormField)
            state.formEvent(0, PdfFormEvent.SelectAll())
            for (c in "Lovelace") state.formEvent(0, PdfFormEvent.Char(c.code))
            state.formEvent(0, PdfFormEvent.KillFocus())
            assertNull(state.focusedFormField)
            assertTrue(state.isModified)
            assertNotEquals(before, state.pageRevision(0))
            assertEquals("Lovelace", state.formWidgets(0)[0].formField?.value)

            val saved = assertNotNull(state.save())
            assertFalse(state.isModified)
            state.open(saved)
            assertEquals("Lovelace", state.formWidgets(0)[0].formField?.value)
            state.dispose()
        }

    @Test
    fun pageEditsReloadEveryPage() =
        runTest {
            val state = PdfReaderState()
            state.open(FeaturesPdf.bytes)
            val documentRevision = state.documentRevision
            val pageRevision = state.pageRevision(1)
            state.edit { it.insertBlankPage(0, 200f, 100f) }
            assertEquals(3, state.pageCount)
            assertNotEquals(documentRevision, state.documentRevision)
            assertNotEquals(pageRevision, state.pageRevision(1))
            assertEquals(200f, state.pageSize(0)?.widthPoints)

            val match = state.search("target").first()
            val revision = state.pageRevision(match.pageIndex)
            assertTrue(state.markText(match) >= 0)
            assertNotEquals(revision, state.pageRevision(match.pageIndex))
            assertNotNull(state.pdfDocument)
            state.dispose()
        }
}
