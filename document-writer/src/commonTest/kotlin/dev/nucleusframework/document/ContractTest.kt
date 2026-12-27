package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What the API promises when it is misused, and small formats checked by hand. */
class ContractTest {
    @Test
    fun numbersNeverUseExponents() {
        fun text(v: Double) = Bytes().number(v).toByteArray().decodeToString()
        assertEquals(
            listOf("0", "1", "-1", "0.5", "-0.0001", "0", "1000000", "12.3457", "0.1"),
            listOf(0.0, 1.0, -1.0, 0.5, -0.0001, 0.00001, 1e6, 12.34567, 0.1).map(::text),
        )
    }

    /**
     * Readers copy what they find side by side: letters one after the other, each saying its
     * points too, then the points, saying nothing. PDFKit otherwise puts spaces inside words.
     */
    @Test
    fun aLetterSaysItsPoints() {
        val text = "ב\u05B0ג"
        val glyphs = { font: DocumentFont ->
            // As a shaper gives them: left to right, the point before its letter, in its own cluster
            listOf(
                PageGlyph(font.glyph('ג'.code), 0f, 0f, 2, 3),
                PageGlyph(font.glyph(0x5B0), 9f, -1f, 1, 2),
                PageGlyph(font.glyph('ב'.code), 7f, 0f, 0, 1),
            )
        }
        val pdf =
            buildPdf {
                font(TestFonts.trueType).let { font ->
                    page(PageSize.A4) { glyphs(font, 10f, 100f, 50f, text, glyphs(font)) }
                }
            }
        val check = FileCheck(pdf)
        assertTrue("<0001><05D2>\n<0003><05D105B0>\nendbfchar" in check.streams("").single { "beginbfchar" in it })
        val shown = check.streams("").single { "TJ" in it }
        // Gimel and bet in one line, then the point alone
        assertTrue(
            Regex(
                "1 0 0 1 100 50 Tm\\[<0001>-?[\\d.]+<0003>\\]TJ\\s1 0 0 1 109 49 Tm\\[<0002>\\]TJ",
            ).containsMatchIn(shown),
            shown,
        )
    }

    @Test
    fun aDrawingIsHeldOnceForAllItsPages() {
        val pdf =
            buildPdf {
                val square = drawing(10f, 10f) { fill(PagePath.rectangle(PageRectangle(1f, 1f, 9f, 9f))) }
                repeat(3) { page(PageSize.A4) { drawing(square, 20f, 30f, scale = 2f) } }
            }
        val check = FileCheck(pdf)
        assertEquals(1, check.streams("/Subtype/Form").size)
        assertEquals(3, check.streams("").count { "2 0 0 2 20 30 cm" in it && " Do" in it })
        val other = PdfWriter({ _, _, _ -> }).drawing(1f, 1f) {}
        buildPdf { page(PageSize.A4) { assertFailsWith<IllegalArgumentException> { drawing(other, 0f, 0f) } } }
    }

    @Test
    fun printersBoxesStayInsideThePage() {
        buildPdf {
            val size = PageSize(200f, 300f)
            page(size, trim = PageRectangle(20f, 20f, 180f, 280f), bleed = PageRectangle(10f, 10f, 190f, 290f)) {}
            assertFailsWith<IllegalArgumentException> { page(size, trim = PageRectangle(0f, 0f, 201f, 300f)) {} }
            assertFailsWith<IllegalArgumentException> {
                page(size, trim = PageRectangle(0f, 0f, 200f, 300f), bleed = PageRectangle(1f, 1f, 199f, 299f)) {}
            }
        }
    }

    /** Files whose bytes are the same on the JVM, Wasm and iOS; JavaScript has no 32-bit floats. */
    @Test
    fun everyPlatformWritesTheSameFile() {
        if (floatsAreDoubles) return
        var hash = 17L
        for (seed in 1..20) for (b in ProgramFuzzer(kotlin.random.Random(seed)).run().pdf) hash = hash * 31 + b
        assertEquals(SAME_EVERYWHERE, hash)
        for (seed in 1L..20L) for (b in buildXps { PageProgram(seed).run(this) }) hash = hash * 31 + b
        assertEquals(SAME_XPS_EVERYWHERE, hash)
    }

    @Test
    fun aFailedPageLeavesNoTrace() {
        val refs = ArrayList<PdfContentRef>()
        val pdf =
            buildPdf(PdfWriterOptions(tagged = true)) {
                assertFailsWith<UnsupportedOperationException> {
                    page(PageSize.A4) {
                        refs += content { fill(PagePath.rectangle(PageRectangle(0f, 0f, 1f, 1f))) }
                        link(PageRectangle(0f, 0f, 1f, 1f), PdfTarget.page(99))
                        throw UnsupportedOperationException()
                    }
                }
                assertEquals(0, page(PageSize.A4) {})
                assertFailsWith<IllegalArgumentException> { structure { content(refs[0]) } }
            }
        FileCheck(pdf).run()
    }

    @Test
    fun linksMustLeadSomewhere() {
        buildPdf {
            page(PageSize.A4) { link(PageRectangle(0f, 0f, 1f, 1f), PdfTarget.page(1)) }
            assertTrue("page 1" in assertFailsWith<IllegalStateException> { finish() }.message.orEmpty())
            // What was missing can still come
            page(PageSize.A4) { link(PageRectangle(0f, 0f, 1f, 1f), PdfTarget.named("end")) }
            assertTrue("'end'" in assertFailsWith<IllegalStateException> { finish() }.message.orEmpty())
            destination("end", PdfTarget.page(0))
        }
    }

    @Test
    fun aDocumentKeepsToItself() {
        lateinit var font: DocumentFont
        lateinit var image: DocumentImage
        lateinit var canvas: PdfCanvas
        buildPdf {
            font = font(TestFonts.trueType)
            image = image(1, 1, ByteArray(4))
            page(PageSize.A4) { canvas = this }
        }
        assertFailsWith<IllegalStateException> { canvas.fill(PagePath.rectangle(PageRectangle(0f, 0f, 1f, 1f))) }
        buildPdf {
            page(PageSize.A4) {
                assertFailsWith<IllegalArgumentException> { text(font, 9f, 0f, 0f, "A") }
                assertFailsWith<IllegalArgumentException> { image(image, PageRectangle(0f, 0f, 1f, 1f)) }
                assertFailsWith<IllegalStateException> { writer.page(PageSize.A4) {} }
                assertFailsWith<IllegalStateException> { writer.finish() }
            }
        }
        assertFailsWith<IllegalStateException> { buildPdf { } }
    }

    @Test
    fun missingCharactersAreNamed() {
        buildPdf {
            val font = font(TestFonts.trueType)
            page(PageSize.A4) {
                val message =
                    assertFailsWith<IllegalArgumentException> {
                        text(
                            font,
                            9f,
                            0f,
                            0f,
                            "Aé☜",
                        )
                    }.message.orEmpty()
                assertTrue("U+00E9, U+261C" in message, message)
            }
        }
    }

    @Test
    fun standardsAreEnforced() {
        assertFailsWith<IllegalArgumentException> { PdfWriterOptions(universalAccessibility = true) }
        val archive = PdfWriterOptions(PdfConformance.PDF_A_2B)
        buildPdf(archive) {
            assertFailsWith<PdfConformanceException> { attach("a", ByteArray(1)) }
            val font = font(TestFonts.trueType)
            page(PageSize.A4) {
                val square = PagePath.rectangle(PageRectangle(0f, 0f, 1f, 1f))
                assertFailsWith<PdfConformanceException> { fill(square, PagePaint.cmyk(0f, 0f, 0f, 1f)) }
                assertFailsWith<PdfConformanceException> {
                    glyphs(
                        font,
                        9f,
                        0f,
                        0f,
                        "?",
                        listOf(PageGlyph(0, 0f, 0f, 0, 1)),
                    )
                }
            }
        }
        buildPdf(PdfWriterOptions(tagged = true, universalAccessibility = true)) {
            page(PageSize.A4) {}
            assertFailsWith<PdfConformanceException> { finish() }
            metadata = PdfDocumentMetadata(title = "T", language = "he")
            structure {
                assertFailsWith<PdfConformanceException> { element(PdfRole.FIGURE) {} }
                element(PdfRole.PARAGRAPH) {}
            }
        }
    }

    @Test
    fun rightsAreInTheMetadata() {
        fun written(rights: String?) =
            buildPdf {
                metadata = PdfDocumentMetadata(rights = rights)
                page(PageSize.A4) {}
            }.decodeToString()

        val notice = "<rdf:li xml:lang=\"x-default\">© ספר &amp; &lt;more&gt;</rdf:li>"
        assertTrue("<dc:rights><rdf:Alt>$notice</rdf:Alt></dc:rights>" in written("© ספר & <more>"))
        assertTrue("dc:rights" !in written(null))
    }

    @Test
    fun datesAreChecked() {
        PdfDate(2024, 2, 29)
        for (wrong in listOf(Triple(2023, 2, 29), Triple(2024, 13, 1), Triple(2024, 4, 31), Triple(0, 1, 1))) {
            assertFailsWith<IllegalArgumentException> { PdfDate(wrong.first, wrong.second, wrong.third) }
        }
    }

    // Not a constant the compiler would work out
    private val floatsAreDoubles: Boolean get() = listOf(0.1f).sumOf { it.toDouble() } == 0.1

    private companion object {
        /** Changes with what the writer writes, or with the fuzzer: then copy the new one here. */
        const val SAME_XPS_EVERYWHERE = 8805020817892105626L
        const val SAME_EVERYWHERE = 3367759256187196591L
    }
}
