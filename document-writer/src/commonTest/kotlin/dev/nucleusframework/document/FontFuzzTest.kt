package dev.nucleusframework.document

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FontFuzzTest {
    @Test
    fun aDamagedFontIsRefusedOrWorks() {
        var accepted = 0
        Fuzz.run("fonts", COUNT) { random ->
            val original = listOf(TestFonts.trueType, TestFonts.postScript, TestFonts.collection)[random.nextInt(3)]
            val bytes = Fuzz.mutate(random, original)
            val pdf =
                buildPdf {
                    page(PageSize.A5) {
                        val font =
                            try {
                                writer.font(bytes)
                            } catch (_: DocumentFontException) {
                                return@page
                            }
                        accepted++
                        for (c in TestFonts.characters.drop(1)) {
                            // Another failure than this one, here or when the file ends, is a bug
                            try {
                                glyphs(font, 10f, 10f, 10f, "x", listOf(PageGlyph(font.glyph(c), 0f, 0f, 0, 1)))
                            } catch (_: DocumentFontException) {
                                continue
                            }
                        }
                    }
                }
            assertTrue(pdf.size > 100)
        }
        // Or the mutations would only try the first checks
        assertTrue(accepted > COUNT / 10, "$accepted fonts of $COUNT were accepted")
    }

    @Test
    fun otherFilesAreNamedForWhatTheyAre() {
        val font = TestFonts.trueType

        fun message(bytes: ByteArray) =
            assertFailsWith<DocumentFontException> { buildPdf { font(bytes) } }.message.orEmpty()
        assertTrue("WOFF" in message("wOF2".encodeToByteArray() + ByteArray(40)))
        assertTrue("Not a" in message(ByteArray(0)))
        assertTrue("Not a" in message("%PDF-1.7 and more than twelve bytes".encodeToByteArray()))
        assertTrue("truncated" in message(font.copyOf(font.size / 2)))
        assertFailsWith<DocumentFontException> { buildPdf { font(TestFonts.collection, collectionIndex = 2) } }
        assertFailsWith<DocumentFontException> { buildPdf { font(font, collectionIndex = 1) } }
    }

    @Test
    fun metricsAreThoseOfTheFile() {
        buildPdf {
            val font = font(TestFonts.trueType)
            assertEquals("NucleusTest", font.postScriptName)
            assertEquals(2, font.glyph('A'.code))
            assertEquals(0, font.glyph('a'.code))
            assertEquals(0.42f, font.advance(2))
            assertEquals(setOf('a'.code, 0x1F600), font.missing("Aa😀a"))
            assertEquals(12 * (0.42f + 0.25f + 0.43f), font.measure("A B", 12f), 0.001f)
            assertFailsWith<IllegalArgumentException> { font.advance(font.glyphCount) }
            page(PageSize.A4) {}
        }
    }

    private companion object {
        const val COUNT = 1500
    }
}
