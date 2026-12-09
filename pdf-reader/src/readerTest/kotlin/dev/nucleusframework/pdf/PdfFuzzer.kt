package dev.nucleusframework.pdf

import kotlinx.coroutines.CancellationException
import kotlin.math.min
import kotlin.random.Random

/**
 * Seeded PDF fuzzer shared by the JVM (in a child JVM, `PdfTortureMain`) and iOS (in process).
 * [next] makes an input: a mutated document of the corpus, or a well-formed document whose
 * content stream is random, so PDFium's content parser is reached and not only its xref
 * recovery. [exercise] opens it and walks the whole API, checking the contract on every answer.
 */
internal class PdfFuzzer(
    private val random: Random,
) {
    private val corpus: List<ByteArray> =
        listOf(
            TestPdf.bytes,
            EncryptedPdf.bytes,
            ColoredPdf(id = 1, pageCount = 3).bytes,
            ColoredPdf(id = 2, pageCount = 1).bytes,
        )

    /** A fresh input, and how it was made (printed when it breaks something). */
    fun next(): Pair<String, ByteArray> =
        when (random.nextInt(10)) {
            in 0..2 -> "content" to randomContentPdf()
            else -> {
                val seed = corpus[random.nextInt(corpus.size)]
                val rounds = 1 + random.nextInt(4)
                var bytes = seed
                val steps = ArrayList<String>()
                repeat(rounds) {
                    val (name, mutated) = mutate(bytes)
                    steps += name
                    bytes = mutated
                }
                steps.joinToString("+") to bytes
            }
        }

    private fun mutate(input: ByteArray): Pair<String, ByteArray> {
        if (input.isEmpty()) return "empty" to input
        val bytes = input.copyOf()
        return when (random.nextInt(11)) {
            0 -> {
                repeat(1 + random.nextInt(16)) {
                    val i = random.nextInt(bytes.size)
                    bytes[i] = (bytes[i].toInt() xor (1 shl random.nextInt(8))).toByte()
                }
                "bitflip" to bytes
            }
            1 -> {
                repeat(1 + random.nextInt(8)) { bytes[random.nextInt(bytes.size)] = INTERESTING_BYTES.random(random) }
                "bytes" to bytes
            }
            2 -> "truncate" to input.copyOf(random.nextInt(input.size))
            3 -> {
                val from = random.nextInt(input.size)
                val to = min(input.size, from + 1 + random.nextInt(256))
                "delete" to (input.copyOfRange(0, from) + input.copyOfRange(to, input.size))
            }
            4 -> {
                val from = random.nextInt(input.size)
                val chunk = input.copyOfRange(from, min(input.size, from + 1 + random.nextInt(512)))
                val at = random.nextInt(input.size)
                "duplicate" to (input.copyOfRange(0, at) + chunk + input.copyOfRange(at, input.size))
            }
            5 -> {
                val other = corpus[random.nextInt(corpus.size)]
                val cut = random.nextInt(input.size)
                "splice" to (input.copyOfRange(0, cut) + other.copyOfRange(random.nextInt(other.size), other.size))
            }
            6 -> "number" to replaceToken(input, NUMBER, INTERESTING_NUMBERS)
            7 -> "keyword" to replaceToken(input, KEYWORD, KEYWORDS)
            8 -> {
                val depth = 1 + random.nextInt(20_000)
                val open = if (random.nextBoolean()) "[" else "<<"
                val at = random.nextInt(input.size)
                "nesting$depth" to
                    (
                        input.copyOfRange(0, at) + open.repeat(depth).encodeToByteArray() +
                            input.copyOfRange(at, input.size)
                    )
            }
            9 -> {
                val at = random.nextInt(input.size)
                "garbage" to
                    (
                        input.copyOfRange(0, at) + Random(random.nextLong()).nextBytes(random.nextInt(1, 2048)) +
                            input.copyOfRange(at, input.size)
                    )
            }
            else ->
                "startxref" to
                    replaceToken(
                        input,
                        Regex("startxref\\s+\\d+"),
                        listOf("startxref 0", "startxref -1", "startxref 99999999", "startxref 9"),
                    )
        }
    }

    private fun replaceToken(
        input: ByteArray,
        pattern: Regex,
        replacements: List<String>,
    ): ByteArray {
        // Latin-1 round trip: one char per byte, so binary content survives.
        val text = input.latin1()
        val matches = pattern.findAll(text).toList()
        if (matches.isEmpty()) return input
        val match = matches[random.nextInt(matches.size)]
        return (
            text.substring(0, match.range.first) + replacements.random(random) +
                text.substring(match.range.last + 1)
        ).latin1Bytes()
    }

    /** A valid document (exact xref) whose page content is a random operator soup. */
    private fun randomContentPdf(): ByteArray {
        val content =
            buildString {
                repeat(1 + random.nextInt(200)) {
                    append(
                        when (random.nextInt(14)) {
                            0 -> "${n()} ${n()} ${n()} ${n()} re f\n"
                            1 -> "${n()} ${n()} ${n()} rg\n"
                            2 -> "BT /F1 ${n()} Tf ${n()} ${n()} Td (${randomString()}) Tj ET\n"
                            3 -> "BT /F1 12 Tf <${randomHex()}> Tj ET\n"
                            4 -> "${n()} ${n()} ${n()} ${n()} ${n()} ${n()} cm\n"
                            5 -> "q\n".repeat(random.nextInt(1, 300))
                            6 -> "Q\n".repeat(random.nextInt(1, 300))
                            7 -> "${n()} w ${n()} ${n()} m ${n()} ${n()} l S\n"
                            8 -> "${n()} ${n()} ${n()} ${n()} ${n()} ${n()} c h B*\n"
                            9 -> "BI /W ${n()} /H ${n()} /BPC 8 /CS /RGB ID ${randomString()} EI\n"
                            10 -> "/Unknown${random.nextInt(9)} Do\n"
                            11 -> "[${randomString()}] ${n()} d\n"
                            12 -> "${n()} Tz ${n()} Tc ${n()} TL T* BT ET\n"
                            else -> "${randomString()}\n"
                        },
                    )
                }
            }
        val width = INTERESTING_NUMBERS.random(random).takeIf { random.nextInt(4) == 0 } ?: "${random.nextInt(1, 2000)}"
        val box = "[0 0 $width ${random.nextInt(1, 2000)}]"
        return PdfWriter.write(listOf(PdfWriter.Page(0, 0, content, mediaBox = box)))
    }

    private fun n(): String =
        if (random.nextInt(6) ==
            0
        ) {
            INTERESTING_NUMBERS.random(random)
        } else {
            (random.nextDouble(-50.0, 900.0)).toString().take(8)
        }

    private fun randomString(): String =
        buildString {
            repeat(random.nextInt(0, 40)) {
                val c = random.nextInt(32, 127).toChar()
                // Balanced parentheses keep the string a string; the backslash stays an escape.
                append(if (c == '(' || c == ')' || c == '\\') ' ' else c)
            }
        }

    private fun randomHex(): String =
        buildString {
            repeat(random.nextInt(0, 64)) { append("0123456789ABCDEF"[random.nextInt(16)]) }
        }

    /**
     * Opens [bytes] (with a password, sometimes the right one) and walks the API. Returns how it
     * went; throws [AssertionError] when an answer breaks the contract. Its choices come from
     * the input itself, not from the generator's [random]: a walk that stops early must not
     * shift every later input, or a seed would not replay the same run.
     */
    suspend fun exercise(bytes: ByteArray): String {
        val random = Random(bytes.contentHashCode())
        val password = if (random.nextInt(3) == 0) EncryptedPdf.PASSWORD else null
        val doc =
            try {
                openPdfDocument(bytes, password)
            } catch (e: CancellationException) {
                throw e
            } catch (_: PdfFormatException) {
                return "format"
            } catch (_: PdfPasswordException) {
                return "password"
            } catch (e: IllegalStateException) {
                return "refused:${e.message}"
            } catch (e: Throwable) {
                throw AssertionError("open threw ${e::class.simpleName}: ${e.message}", e)
            }
        try {
            check(doc.pageCount >= 0, "pageCount ${doc.pageCount}")
            val pages =
                if (doc.pageCount == 0) {
                    listOf(0)
                } else {
                    (listOf(0, doc.pageCount - 1, doc.pageCount) + List(3) { random.nextInt(doc.pageCount) }).distinct()
                }
            for (page in pages) exercisePage(doc, page, random)
            return "opened:${doc.pageCount}"
        } finally {
            doc.close()
        }
    }

    private suspend fun exercisePage(
        doc: PdfDocument,
        page: Int,
        random: Random,
    ) {
        val where = "page $page of ${doc.pageCount}"
        val size = doc.pageSize(page)
        check(size.widthPoints.isFinite() && size.heightPoints.isFinite(), "$where: size $size")
        val w = 1 + random.nextInt(96)
        val h = 1 + random.nextInt(96)
        val quality = if (random.nextBoolean()) RenderQuality.FULL else RenderQuality.PREVIEW
        doc
            .renderPage(
                page,
                w,
                h,
                quality,
            )?.let { check(it.width == w && it.height == h, "$where: ${it.width}x${it.height}") }

        val text = doc.pageText(page)
        val layout = doc.pageTextLayout(page)
        check(layout.charCount >= 0 && layout.rectCount >= 0, "$where: counts")
        if (layout.charCount > 0) {
            check(layout.pageIndex == page, "$where: layout of page ${layout.pageIndex}")
            // PDFium leaves some characters out of FPDFText_GetText (C1 controls, for one) but
            // keeps them in the per-character API: the text is the layout, minus those, in order.
            // It also writes U+FFFE for a character the layout gives as U+0002 (found by the fuzzer).
            val fromLayout =
                buildString {
                    for (i in 0 until layout.charCount) {
                        val codePoint = layout.codepoint(i)
                        appendCodePoint(if (codePoint == 2) 0xFFFE else codePoint)
                    }
                }
            check(
                text.isSubsequenceOf(fromLayout),
                "$where: text (${text.length} units) is not within the layout's ${layout.charCount} chars",
            )
        }
        for (i in 0 until layout.charCount) {
            check(layout.codepoint(i) in 0..0x10FFFF, "$where: codepoint ${layout.codepoint(i)}")
            check(
                layout.charLeft(i).isFinite() &&
                    layout.charRight(i).isFinite() &&
                    layout.charTop(i).isFinite() &&
                    layout.charBottom(i).isFinite(),
                "$where: char box $i",
            )
        }
        for (i in 0 until layout.rectCount) {
            check(layout.left(i).isFinite() && layout.top(i).isFinite(), "$where: rect $i")
            layout.text(i)
        }
        for (link in doc.pageLinks(page).links) {
            check(
                link.left.isFinite() && link.right.isFinite() && link.top.isFinite() && link.bottom.isFinite(),
                "$where: link $link",
            )
            check(link.destPageIndex in -1 until maxOf(doc.pageCount, 0), "$where: link to page ${link.destPageIndex}")
            check(link.uri != null || link.destPageIndex >= 0, "$where: link with no target")
        }
    }

    private fun check(
        condition: Boolean,
        message: String,
    ) {
        if (!condition) throw AssertionError(message)
    }

    private companion object {
        val INTERESTING_BYTES = "\u0000\u00FF()<>/[]\n\r\\%".map { it.code.toByte() }
        val INTERESTING_NUMBERS =
            listOf(
                "0",
                "-1",
                "1",
                "-0",
                "2147483647",
                "2147483648",
                "-2147483649",
                "4294967296",
                "99999999999999999999",
                "1e308",
                "-1e308",
                "3.4e38",
                "0.00000001",
                "NaN",
                "65535",
                "65536",
            )
        val NUMBER = Regex("-?\\d+(\\.\\d+)?")
        val KEYWORD =
            Regex(
                "\\b(obj|endobj|stream|endstream|xref|trailer|R|/Length|/Count|/Kids|/Type|/Page|/Pages|/Root|/Contents|/MediaBox|/Annots|/Font)\\b",
            )
        val KEYWORDS =
            listOf(
                "obj",
                "endobj",
                "stream",
                "endstream",
                "xref",
                "trailer",
                "R",
                "/Length",
                "/Count",
                "/Kids",
                "/Type",
                "/Page",
                "/Pages",
                "/Root",
                "/Contents",
                "/MediaBox",
                "null",
                "",
                "1 0 R",
                "0 0 R",
                "9999 0 R",
            )
    }
}

private fun ByteArray.latin1(): String =
    buildString(size) {
        for (b in this@latin1) append((b.toInt() and 0xFF).toChar())
    }

private fun String.latin1Bytes(): ByteArray = ByteArray(length) { this[it].code.toByte() }

/** Appends [codePoint] as UTF-16 (a surrogate pair outside the BMP); invalid values as U+FFFD. */
internal fun StringBuilder.appendCodePoint(codePoint: Int): StringBuilder =
    when {
        codePoint in 0xD800..0xDFFF -> append(codePoint.toChar())
        codePoint in 0..0xFFFF -> append(codePoint.toChar())
        codePoint in 0x10000..0x10FFFF -> {
            val v = codePoint - 0x10000
            append((0xD800 + (v shr 10)).toChar()).append((0xDC00 + (v and 0x3FF)).toChar())
        }
        else -> append('\uFFFD')
    }

private fun String.isSubsequenceOf(other: String): Boolean {
    var j = 0
    for (c in this) {
        while (j < other.length && other[j] != c) j++
        if (j == other.length) return false
        j++
    }
    return true
}
