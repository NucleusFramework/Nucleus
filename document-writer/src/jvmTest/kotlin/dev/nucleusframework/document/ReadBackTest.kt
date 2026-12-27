package dev.nucleusframework.document

import dev.nucleusframework.pdf.PdfBitmap
import dev.nucleusframework.pdf.PdfDocument
import dev.nucleusframework.pdf.openPdfDocument
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What PDFium, which shares no code with the writer, sees in the files it makes. */
@OptIn(InternalNucleusDocumentApi::class)
class ReadBackTest {
    private val fonts =
        mapOf(
            "truetype" to TestFonts.trueType,
            "postscript" to TestFonts.postScript,
            "collection" to TestFonts.collection,
        )

    @Test
    fun textIsReadAndDrawnWithEveryKindOfFont() {
        for ((kind, bytes) in fonts) {
            val pdf =
                buildPdf {
                    val font = font(bytes)
                    page(PageSize(300f, 200f)) { text(font, 20f, 20f, 100f, "HELLO WORLD Å") }
                }
            read(pdf, "text-$kind") {
                assertEquals("HELLO WORLD Å", pageText(0).trim(), kind)
                val image = assertNotNull(renderPage(0, 600, 400))
                // The H (glyph 9) is a box: 0.05 to 0.44 em wide, 0.545 em high, from the baseline up
                assertDark(image, 20f + 20 * 0.25f, 100f + 20 * 0.25f, 400, kind)
                assertLight(image, 20f + 20 * 0.25f, 100f - 3f, 400, kind)
                assertLight(image, 20f + 20 * 0.25f, 100f + 20 * 0.7f, 400, kind)
                // Å is a composite in TrueType: its mark, a B at half scale, sits above its A
                val mark =
                    20f + "HELLO WORLD ".sumOf { TestFonts.advance(TestFonts.characters.indexOf(it.code)) } * 0.02f
                if (kind != "postscript") assertDark(image, mark + 20 * 0.2f, 100f + 20 * 0.72f, 400, kind)
            }
        }
    }

    @Test
    fun aPrinterGetsThePagesItAsksFor() {
        for (reversed in listOf(false, true)) {
            val sheets =
                object : PageSheets {
                    override val isReversed = reversed

                    // Twice as large, at the top right of A4
                    override fun place(size: PageSize) =
                        PageOnSheet(PageSize.A4, PageMatrix(2f, 0f, 0f, 2f, 395f, 642f))

                    override fun keeps(
                        place: Int,
                        count: Int,
                    ) = place in listOf(0, 1, 39, count - 1)
                }
            val out = ByteArrayOutputStream()
            val writer = pdfForSheets(DocumentOutput(out::write), sheets)
            val font = writer.font(TestFonts.trueType)
            // Named after their index; the last one written comes first
            for (i in 0..40) {
                val name = "${'A' + i / 26}${'A' + i % 26}"
                writer.page(PageSize(100f, 100f), isFront = i == 40) {
                    text(font, 10f, 10f, 50f, name)
                    // Past the page, on the sheet
                    fill(PagePath.rectangle(PageRectangle(-50f, 0f, 5f, 100f)))
                }
            }
            writer.finish()
            read(out.toByteArray(), "sheets") {
                val names = List(pageCount) { pageText(it).trim() }
                val expected = listOf("BO", "AA", "BM", "BN")
                assertEquals(if (reversed) expected.reversed() else expected, names)
                val image = assertNotNull(renderPage(0, 595, 842))
                assertDark(image, 400f, 742f, 1684, "inside")
                assertLight(image, 380f, 742f, 1684, "cut")
            }
        }
        assertFailsWith<IllegalStateException> {
            val nothing =
                object : PageSheets {
                    override val isReversed = false

                    override fun place(size: PageSize) = PageOnSheet(size, PageMatrix.Identity)

                    override fun keeps(
                        place: Int,
                        count: Int,
                    ) = false
                }
            pdfForSheets(DocumentOutput { _, _, _ -> }, nothing).also { it.page(PageSize.A4) {} }.finish()
        }
    }

    @Test
    fun graphicsStayWhereTheyAreDrawn() {
        val pdf =
            buildPdf {
                page(PageSize(100f, 100f)) {
                    fill(PagePath.rectangle(PageRectangle(0f, 0f, 50f, 50f)), PagePaint.rgb(255, 0, 0))
                    state {
                        transform(PageMatrix.translate(50f, 50f))
                        clip(PagePath.rectangle(PageRectangle(0f, 0f, 25f, 50f)))
                        fill(PagePath.rectangle(PageRectangle(0f, 0f, 50f, 50f)), PagePaint.rgb(0, 0, 255))
                    }
                    group(opacity = 0.5f) {
                        fill(PagePath.rectangle(PageRectangle(60f, 10f, 90f, 40f)), PagePaint.Black)
                        fill(PagePath.rectangle(PageRectangle(60f, 10f, 90f, 40f)), PagePaint.Black)
                    }
                    val stops =
                        listOf(PageGradientStop(0f, PagePaint.rgb(0, 255, 0)), PageGradientStop(1f, PagePaint.White))
                    fill(
                        PagePath.rectangle(PageRectangle(0f, 60f, 40f, 100f)),
                        PagePaint.linearGradient(0f, 0f, 40f, 0f, stops),
                    )
                }
            }
        read(pdf, "graphics") {
            val image = assertNotNull(renderPage(0, 200, 200))
            assertEquals(Triple(255, 0, 0), image.at(25f, 25f, 100))
            assertEquals(Triple(0, 0, 255), image.at(60f, 75f, 100))
            assertEquals(Triple(255, 255, 255), image.at(90f, 75f, 100))
            val (gray, _, _) = image.at(75f, 25f, 100)
            assertTrue(gray in 125..130, "a group blends once: $gray")
            val (start, _, _) = image.at(2f, 80f, 100)
            val (end, _, _) = image.at(38f, 80f, 100)
            assertTrue(start < 40 && end > 215, "gradient from $start to $end")
        }
    }

    @Test
    fun tilesMasksAndScaledGroups() {
        val pdf =
            buildPdf {
                // A red square in the corner of each 10 points
                val tile =
                    tile(10f, 10f) { fill(PagePath.rectangle(PageRectangle(0f, 0f, 5f, 5f)), PagePaint.rgb(255, 0, 0)) }
                val whole = PagePath.rectangle(PageRectangle(0f, 0f, 100f, 100f))
                page(PageSize(100f, 100f)) {
                    fill(PagePath.rectangle(PageRectangle(0f, 0f, 50f, 50f)), tile)
                    state {
                        transform(PageMatrix.translate(50f, 0f).then(PageMatrix.Identity))
                        // The tile starts from the canvas's origin, moved
                        fill(PagePath.rectangle(PageRectangle(0f, 0f, 50f, 50f)), tile)
                    }
                    masked(mask = { fill(PagePath.rectangle(PageRectangle(0f, 50f, 25f, 100f)), PagePaint.White) }) {
                        clip(PagePath.rectangle(PageRectangle(0f, 50f, 50f, 100f)))
                        fill(whole, PagePaint.rgb(0, 0, 255))
                    }
                    state {
                        // Far past the page's size in these coordinates, not on the page
                        transform(PageMatrix.scale(0.1f))
                        group {
                            fill(
                                PagePath.rectangle(PageRectangle(600f, 600f, 900f, 900f)),
                                PagePaint.rgb(0, 128, 0),
                            )
                        }
                    }
                }
            }
        read(pdf, "tiles") {
            val image = assertNotNull(renderPage(0, 400, 400))
            for (x in listOf(2.5f, 32.5f, 52.5f, 82.5f)) {
                assertEquals(Triple(255, 0, 0), image.at(x, 12.5f, 100), "tile at $x")
                assertEquals(Triple(255, 255, 255), image.at(x + 5, 12.5f, 100), "between tiles at $x")
            }
            assertEquals(Triple(0, 0, 255), image.at(10f, 75f, 100))
            assertEquals(Triple(255, 255, 255), image.at(40f, 75f, 100))
            assertEquals(Triple(0, 128, 0), image.at(75f, 75f, 100))
        }
    }

    @Test
    fun fieldsAreReadShownAndFilledIn() {
        val pdf =
            buildPdf {
                val font = font(TestFonts.trueType)
                page(PageSize(300f, 300f)) {
                    field(
                        PageRectangle(10f, 260f, 200f, 280f),
                        PdfField.Text("name", font, "ADA", description = "Your name", required = true),
                    )
                    field(
                        PageRectangle(10f, 200f, 200f, 250f),
                        PdfField.Text("notes", font, "ONE\nTWO", multiline = true),
                    )
                    field(PageRectangle(10f, 170f, 30f, 190f), PdfField.CheckBox("agree", checked = true))
                    field(PageRectangle(10f, 140f, 30f, 160f), PdfField.RadioButton("size", "SMALL"))
                    field(
                        PageRectangle(10f, 100f, 200f, 120f),
                        PdfField.Choice("city", font, listOf("PARIS", "HAIFA"), selected = 1),
                    )
                    field(
                        PageRectangle(10f, 40f, 200f, 90f),
                        PdfField.Choice("list", font, listOf("A", "B"), dropDown = false),
                    )
                    assertFailsWith<IllegalArgumentException> {
                        field(
                            PageRectangle(0f, 0f, 9f, 9f),
                            PdfField.CheckBox("agree"),
                        )
                    }
                    assertFailsWith<IllegalArgumentException> {
                        field(
                            PageRectangle(0f, 0f, 9f, 9f),
                            PdfField.RadioButton("size", "SMALL"),
                        )
                    }
                    assertFailsWith<IllegalArgumentException> {
                        field(
                            PageRectangle(0f, 0f, 99f, 9f),
                            PdfField.Text("x", font, "é"),
                        )
                    }
                }
                page(PageSize(300f, 300f)) {
                    field(PageRectangle(10f, 140f, 30f, 160f), PdfField.RadioButton("size", "גדול", selected = true))
                    assertFailsWith<IllegalArgumentException> {
                        field(PageRectangle(0f, 0f, 9f, 9f), PdfField.RadioButton("size", "X", selected = true))
                    }
                }
            }
        read(pdf, "fields") {
            val fields = annotations(0).map { assertNotNull(it.formField) }
            assertEquals(listOf("name", "notes", "agree", "size", "city", "list"), fields.map { it.name })
            assertEquals("ADA", fields[0].value)
            assertEquals("Your name", fields[0].alternateName)
            assertTrue(fields[0].isRequired && !fields[1].isRequired)
            assertTrue(fields[2].isChecked && !fields[3].isChecked)
            assertEquals(listOf("PARIS" to false, "HAIFA" to true), fields[4].options.map { it.label to it.isSelected })
            assertTrue(assertNotNull(annotations(1).single().formField).isChecked)
            val before = assertNotNull(renderPage(0, 600, 600))
            assertTrue(setFormFieldText(0, 0, "Grace"))
            assertTrue(setFormFieldChecked(0, 2, false))
            assertTrue(selectFormFieldOption(0, 4, 0))
            val saved = assertNotNull(save())
            openPdfDocument(saved).use { again ->
                val filled = again.annotations(0).map { assertNotNull(it.formField) }
                assertEquals("Grace", filled[0].value)
                assertTrue(!filled[2].isChecked)
                assertEquals("PARIS", filled[4].value)
                val after = assertNotNull(again.renderPage(0, 600, 600))
                assertTrue(!before.pixels.contentEquals(after.pixels))
            }
        }
    }

    @Test
    fun imagesKeepTheirPixels() {
        val rgba = ByteArray(16)
        for ((i, c) in listOf(0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0x00000000).withIndex()) {
            rgba[4 * i] = (c shr 16).toByte()
            rgba[4 * i + 1] = (c shr 8).toByte()
            rgba[4 * i + 2] = c.toByte()
            rgba[4 * i + 3] = (c shr 24).toByte()
        }
        val pdf =
            buildPdf {
                val image = image(2, 2, rgba)
                page(PageSize(100f, 100f)) { image(image, PageRectangle(0f, 0f, 100f, 100f)) }
            }
        read(pdf, "image") {
            val image = assertNotNull(renderPage(0, 200, 200))
            assertEquals(Triple(255, 0, 0), image.at(10f, 90f, 100))
            assertEquals(Triple(0, 255, 0), image.at(90f, 90f, 100))
            assertEquals(Triple(0, 0, 255), image.at(10f, 10f, 100))
            assertEquals(Triple(255, 255, 255), image.at(90f, 10f, 100))
        }
    }

    @Test
    fun navigationLeadsWhereItShould() {
        val pdf =
            buildPdf {
                metadata = PdfDocumentMetadata(title = "שולחן (ערוך)", author = "A\\B", language = "he")
                viewing = PdfViewing(rightToLeft = true, showOutline = true)
                repeat(100) { i ->
                    page(PageSize.A5) {
                        link(PageRectangle(10f, 10f, 50f, 20f), PdfTarget.page(99 - i, top = 300f))
                        link(PageRectangle(10f, 30f, 50f, 40f), PdfTarget.uri("https://example.org/א ב"))
                        link(PageRectangle(10f, 50f, 50f, 60f), PdfTarget.named("fin"))
                    }
                }
                destination("fin", PdfTarget.page(42))
                for (i in 0 until 200) destination("n$i", PdfTarget.page(i % 100))
                pageLabels(0, PdfLabelStyle.LOWER_ROMAN)
                pageLabels(4, PdfLabelStyle.DECIMAL, prefix = "p")
                outline {
                    entry(
                        "סימן א",
                        PdfTarget.page(3),
                    ) { entry("סעיף ב", PdfTarget.page(7)) { entry("c", PdfTarget.named("fin")) } }
                    entry("web", PdfTarget.uri("https://example.org"))
                }
                attach("notes.txt", "hello".encodeToByteArray(), "text/plain")
            }
        read(pdf, "navigation") {
            assertEquals(100, pageCount)
            assertEquals("שולחן (ערוך)", metadata.title)
            assertEquals("A\\B", metadata.author)
            val outline = outline()
            assertEquals(listOf("סימן א", "web"), outline.map { it.title })
            assertEquals(3, outline[0].pageIndex)
            assertEquals(7, outline[0].children[0].pageIndex)
            assertEquals(42, outline[0].children[0].children[0].pageIndex)
            assertEquals("https://example.org", outline[1].uri)
            for (page in listOf(0, 31, 32, 99)) {
                val links = pageLinks(page).links
                assertEquals(listOf(99 - page, 42), links.filter { it.uri == null }.map { it.destPageIndex })
                assertEquals("https://example.org/%D7%90%20%D7%91", links.single { it.uri != null }.uri)
            }
            assertEquals(listOf("i", "iv", "p1", "p96"), listOf(0, 3, 4, 99).map { pageLabel(it) })
            assertEquals("hello", attachmentBytes(0)?.decodeToString())
        }
    }

    @Test
    fun rightToLeftLettersAreRead() {
        val text = "(אב)"
        val pdf =
            buildPdf {
                val font = font(TestFonts.trueType)
                // Mirrored glyphs, left to right; the shapes do not matter here
                val glyphs =
                    listOf(5 to 3, 30 to 2, 29 to 1, 4 to 0).mapIndexed { i, (id, at) ->
                        PageGlyph(
                            id,
                            12f * i,
                            0f,
                            at,
                            at + 1,
                        )
                    }
                page(PageSize(200f, 100f)) { glyphs(font, 20f, 20f, 50f, text, glyphs) }
            }
        // PDFium mirrors parentheses itself, and gives such lines in visual order
        read(pdf, "clusters") { assertEquals(setOf('א', 'ב'), pageText(0).filter { it.isLetter() }.toSet()) }
    }

    @Test
    fun conformingDocuments() {
        for (conformance in PdfConformance.entries) {
            for (accessible in listOf(false, true)) {
                for ((kind, bytes) in fonts) {
                    val name = "$conformance-${if (accessible) "ua1" else "plain"}-$kind".lowercase()
                    read(conforming(PdfWriterOptions(conformance, accessible, accessible), bytes), name) {
                        assertEquals(2, pageCount)
                        assertEquals(accessible, info()?.isTagged)
                    }
                }
            }
        }
    }

    private fun conforming(
        options: PdfWriterOptions,
        fontBytes: ByteArray,
    ) = buildPdf(options) {
        metadata =
            PdfDocumentMetadata(
                "Title & <more>",
                "Author",
                "Subject",
                listOf("a", "b"),
                "Test",
                "en-US",
                PdfDate(2026, 12, 24, 14, 5, 6, 120),
                "Rights & <more>",
            )
        val font = font(fontBytes)
        val picture = image(2, 1, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        val contents = ArrayList<PdfContentRef>()

        fun PdfCanvas.piece(block: PdfCanvas.() -> Unit) {
            if (options.tagged) contents += content(block) else block()
        }
        repeat(2) { n ->
            page(PageSize.A5) {
                piece { text(font, 20f, 40f, 500f, "HEADING") }
                // A letter of two glyphs
                piece {
                    glyphs(
                        font,
                        12f,
                        40f,
                        460f,
                        "אב",
                        listOf(PageGlyph(30, 0f, 0f, 1, 2), PageGlyph(29, 9f, 0f, 0, 1), PageGlyph(29, 9f, 3f, 0, 1)),
                    )
                }
                piece { image(picture, PageRectangle(40f, 300f, 140f, 350f)) }
                stroke(PagePath.line(40f, 290f, 300f, 290f), stroke = PageStroke(0.5f, dash = listOf(3f, 2f)))
                group(0.5f, PdfBlendMode.MULTIPLY) {
                    val stops =
                        listOf(PageGradientStop(0f, PagePaint.Black), PageGradientStop(1f, PagePaint.rgb(0xFF8800)))
                    fill(
                        PagePath { ellipse(PageRectangle(40f, 200f, 140f, 250f)) },
                        PagePaint.radialGradient(90f, 225f, 50f, stops),
                    )
                }
                piece { text(font, 12f, 40f, 100f, "LINK") }
                contents += link(PageRectangle(40f, 95f, 80f, 110f), PdfTarget.page(1 - n), "The other page")
                val name = PdfField.Text("name$n", font, "ADA", description = "Your name")
                contents += field(PageRectangle(40f, 60f, 140f, 80f), name)
                contents +=
                    field(
                        PageRectangle(150f, 60f, 170f, 80f),
                        PdfField.CheckBox("box$n", checked = true, description = "Yes?"),
                    )
                contents +=
                    field(
                        PageRectangle(180f, 60f, 200f, 80f),
                        PdfField.RadioButton("choice", "$n", description = "Which"),
                    )
            }
        }
        outline { entry("One", PdfTarget.page(0)) }
        if (options.conformance?.part == 3) {
            attach("data.csv", "a,b".encodeToByteArray(), "text/csv", "Data", PdfDate(2026, 12, 24))
        }
        if (options.tagged) {
            structure {
                contents.chunked(8).forEach { page ->
                    val (heading, letters, figure, link, area) = page
                    element(PdfRole.HEADING_1) { content(heading) }
                    element(PdfRole.PARAGRAPH, language = "he") { content(letters) }
                    element(PdfRole.FIGURE, alternative = "Two pixels") { content(figure) }
                    element(PdfRole.PARAGRAPH) { element(PdfRole.LINK) { content(link, area) } }
                    for (field in page.drop(5)) element(PdfRole.FORM) { content(field) }
                }
            }
        }
    }

    private fun read(
        pdf: ByteArray,
        name: String,
        block: suspend PdfDocument.() -> Unit,
    ) {
        File("build/samples").apply { mkdirs() }.resolve("$name.pdf").writeBytes(pdf)
        runBlocking { openPdfDocument(pdf).use { it.block() } }
    }

    private fun PdfBitmap.at(
        x: Float,
        y: Float,
        pageHeight: Int,
    ): Triple<Int, Int, Int> {
        val scale = height.toFloat() / pageHeight
        val argb = argb((x * scale).toInt(), (height - y * scale).toInt())
        return Triple((argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF)
    }

    private fun assertDark(
        image: PdfBitmap,
        x: Float,
        y: Float,
        h: Int,
        name: String,
    ) = assertTrue(image.at(x, y, h / 2).first < 60, "$name: light at $x, $y")

    private fun assertLight(
        image: PdfBitmap,
        x: Float,
        y: Float,
        h: Int,
        name: String,
    ) = assertTrue(image.at(x, y, h / 2).first > 200, "$name: dark at $x, $y")
}
