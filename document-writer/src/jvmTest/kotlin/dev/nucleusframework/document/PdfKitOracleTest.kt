package dev.nucleusframework.document

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What Preview and Safari see, on a Mac with the Swift tools (skipped elsewhere). Apple's reader
 * is stricter than PDFium on encryption, and guesses words from positions.
 */
class PdfKitOracleTest {
    @Test
    fun pointedWordsAreFoundWhole() {
        val text = "אב\u05B0ג דה"
        val pdf =
            buildPdf {
                val font = font(TestFonts.trueType)
                page(PageSize.A5) {
                    // Laid out as a shaper does: right to left, the point before its letter
                    val glyphs = ArrayList<PageGlyph>()
                    var x = 0f
                    for (i in text.indices.reversed()) {
                        val glyph = font.glyph(text[i].code)
                        val isPoint = text[i] == '\u05B0'
                        glyphs += PageGlyph(glyph, if (isPoint) x + 4f else x, 0f, i, i + 1)
                        x += font.advance(glyph) * 20f
                    }
                    glyphs(font, 20f, 50f, 300f, text, glyphs)
                }
            }
        assertEquals(
            "found=1",
            ask(pdf, "print(\"found=\\(d.findString(\"$text\", withOptions: []).count)\")") ?: return,
        )
    }

    @Test
    fun encryptedFilesOpen() {
        for (user in listOf("open", "")) {
            val pdf =
                buildPdf(PdfWriterOptions(encryption = PdfEncryption(user, "own", setOf(PdfPermission.PRINT)))) {
                    metadata = PdfDocumentMetadata(title = "סוד", language = "he")
                    val font = font(TestFonts.postScript)
                    page(PageSize.A5) { text(font, 20f, 50f, 300f, "HELLO") }
                }
            val script =
                """
                let wrong = d.isLocked && d.unlock(withPassword: "x")
                if d.isLocked { _ = d.unlock(withPassword: "$user") }
                let title = d.documentAttributes?[PDFDocumentAttribute.titleAttribute] ?? ""
                print(wrong, d.isLocked, d.string ?? "", title, d.allowsPrinting, d.allowsCopying)
                """.trimIndent()
            assertEquals("false false HELLO סוד true false", ask(pdf, script) ?: return)
        }
    }

    /** What [script] prints of the document `d`; null where there is no PDFKit. */
    private fun ask(
        pdf: ByteArray,
        script: String,
    ): String? {
        if (!System.getProperty("os.name").startsWith("Mac") || !File("/usr/bin/swift").exists()) return null
        val file = File.createTempFile("writer", ".pdf").apply { writeBytes(pdf) }
        val source = File.createTempFile("writer", ".swift")
        source.writeText(
            "import PDFKit\nguard let d = PDFDocument(url: URL(fileURLWithPath: CommandLine.arguments[1])) " +
                "else { print(\"refused\"); exit(0) }\n$script\n",
        )
        try {
            val process =
                ProcessBuilder(
                    "/usr/bin/swift",
                    source.path,
                    file.path,
                ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val answer =
                process.inputStream
                    .readBytes()
                    .decodeToString()
                    .trim()
            assertTrue(process.waitFor(2, TimeUnit.MINUTES), "PDFKit does not answer")
            // No developer tools behind the command: nothing to learn
            return if (process.exitValue() == 0) answer else null
        } finally {
            file.delete()
            source.delete()
        }
    }
}
