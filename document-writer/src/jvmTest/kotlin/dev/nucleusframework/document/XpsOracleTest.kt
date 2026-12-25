package dev.nucleusframework.document

import dev.nucleusframework.pdf.openPdfDocument
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The same drawing as a PDF, seen by PDFium, and as an XPS document, seen by MuPDF: neither shares code with the
 * writer. Skipped where `mutool` is not installed (Debian: `mupdf-tools`). Pairs that differ stay in build/xps-oracle.
 */
@OptIn(InternalNucleusDocumentApi::class)
class XpsOracleTest {
    private val hasTool = runCatching { run("mutool", "-v") }.isSuccess
    private val directory = File("build/xps-oracle")

    @Test
    fun bothFormatsShowTheSame() {
        if (!hasTool) return println("[xps] skipped: no mutool")
        directory.mkdirs()
        val different = ArrayList<Double>()
        var count = 0
        Fuzz.run("xps oracle", 60) { random ->
            count++
            compare(random).let { if (it > SAME) different += it }
        }
        // Dashes along a curve, sharp corners and shapes without width are each reader's own: a few pairs, by little
        println("[xps] ${different.size} of $count pairs differ: $different")
        assertTrue(different.size <= count / 8 && different.all { it < MOST_DIFFERENT }, "$different")
    }

    /** Draws a random page both ways, and gives the part of pixels that differ. */
    private fun compare(random: Random): Double {
        val seed = random.nextLong()
        val name = seed.toULong().toString(16)
        // Half of them on a printer's sheet, as nucleus.print writes them
        val sheets = if (random.nextBoolean()) OnSheets(random) else null
        val document = write(seed) { if (sheets == null) XpsWriter(it) else xpsForSheets(it, sheets) }
        val xps = drawXps(name, document)
        val file = write(seed) { if (sheets == null) PdfWriter(it) else pdfForSheets(it, sheets) }
        val pdf = drawPdf(file, xps.width, xps.height)
        val part = difference(pdf, xps)
        if (part <= SAME) return part
        File(directory, "$name.pdf").writeBytes(file)
        File(directory, "$name.xps").writeBytes(document)
        ImageIO.write(pdf, "png", File(directory, "$name.pdf.png"))
        ImageIO.write(xps, "png", File(directory, "$name.xps.png"))
        return part
    }

    private fun write(
        seed: Long,
        writer: (DocumentOutput) -> DocumentWriter<PageCanvas>,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        writer(DocumentOutput(bytes::write)).also { PageProgram(seed).run(it) }.finish()
        return bytes.toByteArray()
    }

    /** A quarter turn, smaller, in the middle of A4. */
    private class OnSheets(
        random: Random,
    ) : PageSheets {
        private val scale = 0.5f + random.nextFloat()
        override val isReversed = false

        override fun place(size: PageSize): PageOnSheet {
            val x = (PageSize.A4.width + size.height * scale) / 2
            val y = (PageSize.A4.height - size.width * scale) / 2
            return PageOnSheet(PageSize.A4, PageMatrix(0f, scale, -scale, 0f, x, y))
        }

        override fun keeps(
            place: Int,
            count: Int,
        ) = true
    }

    /** The part of pixels that no pixel around the same place looks like: edges may fall on either side. */
    private fun difference(
        a: BufferedImage,
        b: BufferedImage,
    ): Double {
        val width = minOf(a.width, b.width)
        val height = minOf(a.height, b.height)
        var count = 0
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                if (!hasLike(a.getRGB(x, y), b, x, y) || !hasLike(b.getRGB(x, y), a, x, y)) count++
            }
        }
        return count.toDouble() / (width * height)
    }

    private fun hasLike(
        color: Int,
        image: BufferedImage,
        x: Int,
        y: Int,
    ): Boolean {
        for (dy in -1..1) for (dx in -1..1) if (isLike(color, image.getRGB(x + dx, y + dy))) return true
        return false
    }

    private fun isLike(
        a: Int,
        b: Int,
    ) = listOf(0, 8, 16).all { abs((a shr it and 0xFF) - (b shr it and 0xFF)) < TOLERANCE }

    private fun drawPdf(
        document: ByteArray,
        width: Int,
        height: Int,
    ): BufferedImage {
        val bitmap = runBlocking { openPdfDocument(document).use { assertNotNull(it.renderPage(0, width, height)) } }
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) for (x in 0 until width) image.setRGB(x, y, bitmap.argb(x, y))
        return image
    }

    private fun drawXps(
        name: String,
        document: ByteArray,
    ): BufferedImage {
        val file = File(directory, "$name.xps").apply { writeBytes(document) }
        val image = File(directory, "$name.xps.png")
        val said = run("mutool", "draw", "-q", "-r", "72", "-o", image.path, file.path)
        // Debian builds it without color profiles, and it says so
        val complaints = said.lines().filter { it.isNotBlank() && "ICC support" !in it }
        assertEquals(emptyList(), complaints, "$name: what MuPDF complains of")
        return ImageIO.read(image).also {
            file.delete()
            image.delete()
        }
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val said = process.inputStream.bufferedReader().readText()
        check(process.waitFor(1, TimeUnit.MINUTES) && process.exitValue() == 0) { said }
        return said
    }

    private companion object {
        const val SAME = 0.004
        const val MOST_DIFFERENT = 0.05
        const val TOLERANCE = 48
    }
}
