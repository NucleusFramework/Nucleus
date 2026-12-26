package dev.nucleusframework.document

import kotlin.random.Random

/**
 * Writes a document with random calls, some with arguments no one should give. A refused call must
 * throw one of the documented exceptions and leave the document as it was: what comes out is
 * always a sound file, whose pages, outline and links [Made] tells.
 */
internal class ProgramFuzzer(
    private val random: Random,
) {
    class Made(
        val pdf: ByteArray,
        val pageCount: Int,
        val outlineCount: Int,
        val linksPerPage: List<Int>,
        val refused: Int,
        val calls: Int,
    )

    private class Interrupted : RuntimeException("the caller's own exception")

    private var refused = 0
    private var calls = 0
    private val linksPerPage = ArrayList<Int>()
    private var outlineCount = 0
    private val contents = ArrayList<PdfContentRef>()
    private var pageContents = ArrayList<PdfContentRef>()
    private var pageLinks = 0
    private val tiles = ArrayList<PagePaint>()

    fun run(): Made {
        val tagged = random.nextInt(3) == 0
        val options =
            PdfWriterOptions(
                if (random.nextInt(4) ==
                    0
                ) {
                    PdfConformance.entries.random(random)
                } else {
                    null
                },
                tagged,
            )
        val pdf =
            buildPdf(options) {
                val fonts = listOf(TestFonts.trueType, TestFonts.postScript).map { font(it) }
                val images = listOf(image(3, 2, random.nextBytes(24)), png(TestImages.png(random)))
                repeat(random.nextInt(3)) {
                    try {
                        attempt {
                            tiles +=
                                tile(
                                    number(5f, 200f),
                                    number(5f, 200f),
                                ) { repeat(random.nextInt(6)) { step(fonts, images, options, depth = 3) } }
                        }
                    } catch (_: Interrupted) {
                        // No tile
                    }
                }
                repeat(random.nextInt(1, 6)) { page(fonts, images, options) }
                if (pageCount == 0) {
                    page(PageSize.A4) {}
                    linksPerPage += 0
                }
                extras(options)
            }
        return Made(pdf, linksPerPage.size, outlineCount, linksPerPage, refused, calls)
    }

    private fun PdfWriter.page(
        fonts: List<DocumentFont>,
        images: List<DocumentImage>,
        options: PdfWriterOptions,
    ) {
        pageContents = ArrayList()
        pageLinks = 0
        try {
            page(
                PageSize(3f + random.nextFloat() * 2000, 3f + random.nextFloat() * 2000),
                rotation =
                    90 * random.nextInt(-5, 5),
            ) {
                repeat(random.nextInt(40)) { step(fonts, images, options, depth = 0) }
                if (random.nextInt(10) == 0) throw Interrupted()
            }
            linksPerPage += pageLinks
            contents += pageContents
        } catch (_: Interrupted) {
            // The page is left out, whatever it held
        }
    }

    /** Runs [call], which may be refused with a documented exception. */
    private fun attempt(call: () -> Unit) {
        calls++
        try {
            call()
        } catch (e: Interrupted) {
            throw e
        } catch (_: IllegalArgumentException) {
            refused++
        } catch (_: IllegalStateException) {
            refused++
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun PdfCanvas.step(
        fonts: List<DocumentFont>,
        images: List<DocumentImage>,
        options: PdfWriterOptions,
        depth: Int,
    ) {
        val canvas = this
        val nested: PdfCanvas.() -> Unit = {
            repeat(random.nextInt(5)) { step(fonts, images, options, depth + 1) }
            if (random.nextInt(60) == 0) throw Interrupted()
            // A canvas used while an inner one draws must say so, not write in the wrong place
            if (canvas !== this) attempt { canvas.fill(path()) }
        }
        val kind = if (depth > 4) random.nextInt(11) else random.nextInt(18)
        attempt {
            when (kind) {
                0 -> fill(path(), paint(), random.nextBoolean())
                1 -> stroke(path(), paint(), stroke())
                2 -> clip(path(), random.nextBoolean())
                3 -> transform(matrix())
                4 -> opacity(number(0f, 1f), number(0f, 1f))
                5 -> blend(PdfBlendMode.entries.random(random))
                6 -> image(images.random(random), rectangle())
                7 -> text(fonts.random(random), number(0.1f, 60f), number(), number(), string(), paint())
                8, 9 -> glyphs(fonts.random(random))
                10 -> {
                    link(rectangle(), target(), string().takeIf { random.nextBoolean() }).also { pageContents += it }
                    pageLinks++
                }
                11, 12 -> state(nested)
                13 -> group(number(0f, 1f), PdfBlendMode.entries.random(random), nested)
                14 -> masked(mask = nested, content = nested)
                15, 16 -> {
                    field(rectangle(), field(fonts.random(random)))
                    pageLinks++
                }
                else -> if (options.tagged) pageContents += content(nested) else state(nested)
            }
        }
    }

    private fun field(font: DocumentFont): PdfField {
        val name = listOf(string(), "a", "b", "group").random(random)
        val flag = random.nextBoolean()
        return when (random.nextInt(4)) {
            0 ->
                PdfField.Text(
                    name,
                    font,
                    listOf("", "ABC", "AB\nCD", string()).random(random),
                    number(1f, 30f),
                    flag,
                    random.nextInt(9) == 0,
                )
            1 -> PdfField.CheckBox(name, flag, string())
            2 -> PdfField.RadioButton("group", string(), flag)
            else ->
                PdfField.Choice(
                    name,
                    font,
                    List(random.nextInt(4)) { "ABC" },
                    random.nextInt(3),
                    flag,
                    number(1f, 30f),
                )
        }
    }

    private fun PdfCanvas.glyphs(font: DocumentFont) {
        val text = string()
        var x = 0f
        val glyphs =
            List(random.nextInt(30)) {
                val id = if (random.nextInt(200) == 0) random.nextInt() else random.nextInt(font.glyphCount)
                val from = random.nextInt(text.length + 1)
                x += number(-20f, 40f)
                PageGlyph(
                    id,
                    x,
                    if (random.nextInt(4) ==
                        0
                    ) {
                        number(-9f, 9f)
                    } else {
                        0f
                    },
                    from,
                    random.nextInt(from, text.length + 1),
                )
            }
        glyphs(
            font,
            number(0.1f, 60f),
            number(),
            number(),
            text,
            glyphs,
            paint(),
            PdfTextMode.entries.random(random),
            if (random.nextBoolean()) stroke() else null,
        )
    }

    private fun PdfWriter.extras(options: PdfWriterOptions) {
        repeat(random.nextInt(4)) {
            attempt {
                outline { outlineCount += entries(this, 0) }
            }
        }
        attempt {
            pageLabels(
                random.nextInt(-1, pageCount),
                PdfLabelStyle.entries.random(random),
                string(),
                random.nextInt(0, 9999),
            )
        }
        // Links lead to "a", "b" and "c"
        for (name in listOf("a", "b", "c", "a", "", string())) {
            attempt {
                destination(name, PdfTarget.page(random.nextInt(pageCount)))
            }
        }
        attempt { attach(string(), random.nextBytes(20), modified = PdfDate(2026, 2, 28)) }
        attempt {
            metadata =
                PdfDocumentMetadata(
                    string(),
                    string(),
                    string(),
                    List(3) {
                        string()
                    },
                    string(),
                    listOf("he", "en-US", "!").random(random),
                )
        }
        viewing = PdfViewing(random.nextBoolean(), PdfPageLayout.entries.random(random), random.nextBoolean())
        if (options.tagged) {
            val left = ArrayDeque(contents.shuffled(random))
            structure { elements(left, 0) }
            // Twice in the tree is refused
            contents.firstOrNull()?.let { ref -> if (ref !in left) attempt { structure { content(ref) } } }
        }
    }

    private fun PdfStructureScope.elements(
        left: ArrayDeque<PdfContentRef>,
        depth: Int,
    ) {
        repeat(random.nextInt(1, 5)) {
            element(PdfRole.entries.random(random), string().takeIf { random.nextBoolean() }) {
                repeat(random.nextInt(4)) { left.removeFirstOrNull()?.let { content(it) } }
                if (depth < 4 && random.nextInt(3) == 0) elements(left, depth + 1)
            }
        }
    }

    private fun entries(
        scope: PdfOutlineScope,
        depth: Int,
    ): Int {
        var count = 0
        repeat(random.nextInt(1, 4)) {
            scope.entry(string(), safeTarget().takeIf { random.nextInt(5) > 0 }, random.nextBoolean()) {
                if (depth < 5 && random.nextBoolean()) count += entries(this, depth + 1)
            }
            count++
        }
        return count
    }

    // ------------------------------------------------------------ arguments

    private fun number(
        from: Float = -100f,
        to: Float = 700f,
    ): Float =
        when (random.nextInt(150)) {
            0 -> HOSTILE.random(random)
            in 1..8 -> 0f
            else -> from + random.nextFloat() * (to - from)
        }

    private fun rectangle(): PageRectangle {
        val x = number()
        val y = number()
        return PageRectangle(x, y, x + number(0f, 300f), y + number(0f, 300f))
    }

    private fun matrix() =
        when (random.nextInt(5)) {
            0 -> PageMatrix.translate(number(), number())
            1 -> PageMatrix.scale(number(-3f, 3f), number(-3f, 3f))
            2 -> PageMatrix.rotate(number(-720f, 720f), number(), number())
            3 -> PageMatrix.skew(number(-80f, 80f))
            else -> PageMatrix(number(-2f, 2f), number(-2f, 2f), number(-2f, 2f), number(-2f, 2f), number(), number())
        }

    private fun path() =
        PagePath {
            repeat(random.nextInt(6)) {
                when (random.nextInt(9)) {
                    0, 1, 2 -> moveTo(number(), number())
                    3 -> lineTo(number(), number())
                    4 -> curveTo(number(), number(), number(), number(), number(), number())
                    5 -> quadTo(number(), number(), number(), number())
                    6 -> rectangle(rectangle())
                    7 ->
                        if (random.nextBoolean()) {
                            ellipse(
                                rectangle(),
                            )
                        } else {
                            roundRectangle(rectangle(), number(0f, 40f))
                        }
                    else -> close()
                }
            }
        }

    private fun color(): PagePaint =
        when (random.nextInt(4)) {
            0 -> PagePaint.gray(number(0f, 1f))
            1 -> PagePaint.cmyk(number(0f, 1f), number(0f, 1f), number(0f, 1f), number(0f, 1f))
            else -> PagePaint.rgb(random.nextInt())
        }

    private fun paint(): PagePaint {
        if (tiles.isNotEmpty() && random.nextInt(8) == 0) return tiles.random(random)
        if (random.nextInt(4) > 0) return color()
        val stops = List(random.nextInt(1, 6)) { number(0f, 1f) }.sorted().map { PageGradientStop(it, color()) }
        return if (random.nextBoolean()) {
            PagePaint.linearGradient(number(), number(), number(), number(), stops, random.nextBoolean())
        } else {
            PagePaint.radialGradient(number(), number(), number(0f, 300f), stops, random.nextBoolean())
        }
    }

    private fun stroke() =
        PageStroke(
            number(0f, 20f),
            PageLineCap.entries.random(random),
            PageLineJoin.entries.random(random),
            number(1f, 20f),
            List(random.nextInt(4)) { number(0f, 20f) },
            number(0f, 20f),
        )

    private fun safeTarget(): PdfTarget =
        when (random.nextInt(4)) {
            0 -> PdfTarget.uri("https://example.org/" + string())
            1 -> PdfTarget.named(listOf("a", "b", "c").random(random))
            else -> PdfTarget.page(0, random.nextInt(500).toFloat())
        }

    private fun target(): PdfTarget =
        if (random.nextInt(20) ==
            0
        ) {
            PdfTarget.page(random.nextInt(-3, 0))
        } else {
            safeTarget()
        }

    private fun string(): String =
        CharArray(random.nextInt(12)) {
            when (random.nextInt(12)) {
                in 0..5 -> 'A' + random.nextInt(26)
                6, 7 -> 'א' + random.nextInt(27)
                8 -> "()<>[]{}/%#\\&'\" ".random(random)
                9 -> random.nextInt(0x20).toChar()
                10 -> (0xD800 + random.nextInt(0x800)).toChar()
                else -> random.nextInt(0x10000).toChar()
            }
        }.concatToString()

    private companion object {
        val HOSTILE =
            listOf(
                Float.NaN,
                Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY,
                Float.MAX_VALUE,
                -Float.MAX_VALUE,
                Float.MIN_VALUE,
                -0f,
                1e6f,
                -1e6f,
                1e-7f,
                -1f,
            )
    }
}
