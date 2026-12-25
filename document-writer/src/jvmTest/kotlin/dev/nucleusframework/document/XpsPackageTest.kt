package dev.nucleusframework.document

import dev.nucleusframework.document.internal.font.FontFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.w3c.dom.Element as XmlElement

/** The parts of an XPS file, read by the JDK's own ZIP and XML. */
@OptIn(InternalNucleusDocumentApi::class)
class XpsPackageTest {
    @Test
    fun anyProgramMakesAWholePackage() =
        Fuzz.run("xps packages", 200) { random -> check(buildXps { PageProgram(random.nextLong()).run(this) }) }

    @Test
    fun pagesAreInTheirOrder() {
        val xps =
            buildXps {
                assertEquals(0, page(PageSize(100f, 100f)) {})
                assertEquals(1, page(PageSize(200f, 100f), rotation = 90) {})
                assertEquals(2, page(PageSize(300f, 100f), isFront = true) {})
            }
        val document = check(xps).getValue("Documents/1/FixedDocument.fdoc").decodeToString()
        assertEquals(
            listOf("3" to "400", "1" to "133.3333", "2" to "133.3333"),
            Regex("Pages/(\\d)\\.fpage\" Width=\"([\\d.]+)\"")
                .findAll(document)
                .map {
                    it.groupValues[1] to
                        it.groupValues[2]
                }.toList(),
        )
    }

    @Test
    fun aPrinterGetsThePagesItAsksFor() {
        val out = ByteArrayOutputStream()
        val sheets =
            object : PageSheets {
                override val isReversed = true

                override fun place(size: PageSize) = PageOnSheet(PageSize.A5, PageMatrix.Identity)

                override fun keeps(
                    place: Int,
                    count: Int,
                ) = place != 1
            }
        val writer = xpsForSheets(DocumentOutput(out::write), sheets)
        repeat(3) { writer.page(PageSize.A4) {} }
        writer.finish()
        val document = check(out.toByteArray()).getValue("Documents/1/FixedDocument.fdoc").decodeToString()
        assertEquals(
            listOf("3", "1"),
            Regex("Pages/(\\d)\\.fpage").findAll(document).map { it.groupValues[1] }.toList(),
        )
    }

    @Test
    fun aFontKeepsItsNumbersAndOnlyTheOutlinesInUse() {
        for (bytes in listOf(TestFonts.standaloneTrueType, TestFonts.standalonePostScript)) {
            val parts =
                check(
                    buildXps {
                        val font = font(bytes)
                        page(PageSize.A4) { text(font, 12f, 20f, 20f, "ABC") }
                    },
                )
            val (name, scrambled) = parts.entries.single { it.key.endsWith(".odttf") }
            val font = unscrambled(name, scrambled)
            assertTrue(font.size < bytes.size, "${font.size} of ${bytes.size}")
            val whole = FontFile(bytes, 0)
            val kept = FontFile(font, 0)
            assertEquals(whole.glyphCount, kept.glyphCount)
            for (c in 'A'..'Z') assertEquals(whole.glyph(c.code), kept.glyph(c.code))
            for (g in 0 until whole.glyphCount) assertEquals(whole.advance(g), kept.advance(g))
        }
    }

    @Test
    fun aPhotographIsWrittenAt96Dpi() {
        // A header alone: one JFIF and one Exif segment, then the frame
        val frame = byteArrayOf(-1, 0xC0.toByte(), 0, 11, 8, 0, 9, 0, 16, 1, 1, 0x11, 0)
        val jfif =
            byteArrayOf(-1, 0xE0.toByte(), 0, 16) + "JFIF\u0000".encodeToByteArray() +
                byteArrayOf(1, 1, 2, 0, 4, 0, 4, 0, 0)
        val exif = byteArrayOf(-1, 0xE1.toByte(), 0, 8) + "Exif\u0000\u0000".encodeToByteArray()
        val end = byteArrayOf(-1, 0xDA.toByte(), 0, 2, 5, 6, -1, 0xD9.toByte())
        val start = byteArrayOf(-1, 0xD8.toByte())
        val parts =
            check(
                buildXps {
                    val image = jpeg(start + jfif + exif + frame + end)
                    page(PageSize.A4) { image(image, PageRectangle(0f, 0f, 16f, 9f)) }
                },
            )
        val at96 = jfif.copyOf().also { byteArrayOf(1, 0, 96, 0, 96).copyInto(it, 11) }
        assertContentEquals(start + at96 + frame + end, parts.getValue("Resources/Images/1.jpg"))
    }

    @Test
    fun whatTheFormatLacksIsRefused() {
        assertFailsWith<DocumentFontException> { buildXps { font(TestFonts.trueType) } }
        assertFailsWith<IllegalStateException> { buildXps {} }
        lateinit var tile: PagePaint
        buildPdf {
            tile = tile(5f, 5f) {}
            page(PageSize.A4) {}
        }
        buildXps {
            page(PageSize.A4) {
                assertFailsWith<IllegalArgumentException> { fill(PagePath.line(0f, 0f, 1f, 1f), tile) }
            }
        }
    }

    /** Every part is there, is XML when it should be, and names what it uses. */
    private fun check(xps: ByteArray): Map<String, ByteArray> {
        val parts = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(xps)).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entry ->
                assertEquals(null, parts.put(entry.name, zip.readBytes()), entry.name)
            }
        }
        val types = parts.getValue("[Content_Types].xml").decodeToString()
        for ((name, content) in parts) {
            if (name !=
                "[Content_Types].xml"
            ) {
                assertTrue("Extension=\"${name.substringAfterLast('.')}\"" in types, name)
            }
            if (name.substringAfterLast('.') in listOf("png", "jpg", "odttf")) continue
            val root = parse(content)
            if (!name.endsWith(".rels")) continue
            for (target in root.children().map {
                it.getAttribute(
                    "Target",
                )
            }) {
                assertTrue(target.drop(1) in parts, target)
            }
        }
        for (name in parts.keys.filter { it.endsWith(".fpage") }) {
            val page = parts.getValue(name).decodeToString()
            val used = Regex("(?:FontUri|ImageSource)=\"([^\"]+)\"").findAll(page).map { it.groupValues[1] }.toSet()
            val relations = parts["Documents/1/Pages/_rels/${name.substringAfterLast('/')}.rels"]
            val declared =
                relations
                    ?.let { r ->
                        parse(r).children().map { it.getAttribute("Target") }
                    }.orEmpty()
                    .toSet()
            assertEquals(used, declared, name)
        }
        for ((name, content) in parts) if (name.endsWith(".odttf")) FontFile(unscrambled(name, content), 0)
        return parts
    }

    private fun parse(xml: ByteArray): XmlElement =
        DocumentBuilderFactory
            .newInstance()
            .newDocumentBuilder()
            .parse(ByteArrayInputStream(xml))
            .documentElement

    private fun XmlElement.children(): List<XmlElement> = List(childNodes.length) { childNodes.item(it) as XmlElement }

    /** ECMA-388, 9.1.7.3: the first 32 bytes are mixed with the GUID that names the font, backwards. */
    private fun unscrambled(
        name: String,
        font: ByteArray,
    ): ByteArray {
        val key =
            name
                .substringAfterLast('/')
                .removeSuffix(".odttf")
                .replace("-", "")
                .chunked(2)
                .map {
                    it.toInt(16)
                }.reversed()
        return font.copyOf().also { for (i in 0 until 32) it[i] = (it[i].toInt() xor key[i % 16]).toByte() }
    }
}
