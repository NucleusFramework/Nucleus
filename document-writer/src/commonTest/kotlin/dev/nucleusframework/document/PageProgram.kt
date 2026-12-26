package dev.nucleusframework.document

import kotlin.random.Random

/**
 * Random drawings any format holds: the same [seed] draws the same on each. Without what they are allowed to show
 * otherwise: inks, and drawings half clear, which a PDF fades shape by shape. Nor half clear radial gradients, which
 * MuPDF shows opaque.
 */
internal class PageProgram(
    private val seed: Long,
    private val size: PageSize = PageSize(300f, 400f),
) {
    private var random = Random(seed)
    private var isOpaque = true

    fun run(writer: DocumentWriter<PageCanvas>) {
        random = Random(seed)
        with(writer) {
            val fonts = listOf(TestFonts.standaloneTrueType, TestFonts.standalonePostScript).map { font(it) }
            // Of one color: readers smooth enlarged pixels each in their way
            val images =
                List(2) { clear ->
                    val pixel = random.nextBytes(4).also { if (clear == 0) it[3] = -1 }
                    image(4, 3, ByteArray(48) { pixel[it % 4] })
                }
            val drawing = drawing(80f, 60f) { repeat(4) { step(fonts, images, null, 2) } }
            page(size, rotation = 90 * random.nextInt(4)) {
                repeat(random.nextInt(4, 16)) { step(fonts, images, drawing, 0) }
            }
        }
    }

    private fun PageCanvas.step(
        fonts: List<DocumentFont>,
        images: List<DocumentImage>,
        drawing: DocumentDrawing?,
        depth: Int,
    ) {
        when (random.nextInt(if (depth > 3) 8 else 11)) {
            0, 1 -> fill(path(), paint(), random.nextBoolean())
            2, 3 -> stroke(path(), paint(), stroke())
            4 -> image(images.random(random), rectangle())
            5, 6 -> glyphs(fonts.random(random))
            7 -> drawing?.let { drawing(it, number(0f, 200f), number(0f, 300f), number(0.5f, 2f)) }
            else ->
                state {
                    val before = isOpaque
                    when (random.nextInt(3)) {
                        0 -> clip(path(), random.nextBoolean())
                        1 -> transform(matrix())
                        else -> {
                            opacity(number(0.2f, 1f), number(0.2f, 1f))
                            isOpaque = false
                        }
                    }
                    // A drawing is not shown where the opacity may have changed
                    repeat(random.nextInt(1, 4)) { step(fonts, images, null, depth + 1) }
                    isOpaque = before
                }
        }
    }

    private fun PageCanvas.glyphs(font: DocumentFont) {
        var x = 0f
        val glyphs =
            List(random.nextInt(1, 12)) {
                val id = random.nextInt(1, font.glyphCount)
                PageGlyph(id, x, if (random.nextInt(4) == 0) number(-9f, 9f) else 0f, 0, 0).also {
                    // At times backwards, as marks are
                    x += number(-6f, 20f)
                }
            }
        glyphs(font, number(8f, 40f), number(0f, 200f), number(0f, 380f), "", glyphs, paint())
    }

    private fun number(
        from: Float,
        to: Float,
    ): Float = from + random.nextFloat() * (to - from)

    private fun x() = number(-20f, size.width + 20)

    private fun y() = number(-20f, size.height + 20)

    private fun rectangle(): PageRectangle {
        val x = x()
        val y = y()
        return PageRectangle(x, y, x + number(1f, 150f), y + number(1f, 150f))
    }

    private fun matrix() =
        when (random.nextInt(4)) {
            0 -> PageMatrix.translate(number(-50f, 50f), number(-50f, 50f))
            1 -> PageMatrix.scale(number(0.4f, 1.6f), number(0.4f, 1.6f) * if (random.nextInt(4) == 0) -1 else 1)
            2 -> PageMatrix.rotate(number(-180f, 180f), size.width / 2, size.height / 2)
            else -> PageMatrix.skew(number(-40f, 40f))
        }

    private fun path() =
        PagePath {
            repeat(random.nextInt(1, 4)) {
                when (random.nextInt(5)) {
                    0 -> rectangle(rectangle())
                    1 -> ellipse(rectangle())
                    2 -> roundRectangle(rectangle(), number(0f, 40f))
                    else -> {
                        moveTo(x(), y())
                        repeat(random.nextInt(1, 5)) {
                            if (random.nextBoolean()) lineTo(x(), y()) else curveTo(x(), y(), x(), y(), x(), y())
                        }
                        if (random.nextBoolean()) close()
                    }
                }
            }
        }

    private fun color() =
        if (random.nextInt(4) ==
            0
        ) {
            PagePaint.gray(random.nextFloat())
        } else {
            PagePaint.rgb(random.nextInt())
        }

    private fun paint(): PagePaint {
        if (random.nextInt(3) > 0) return color()
        val stops = List(random.nextInt(2, 5)) { random.nextFloat() }.sorted().map { PageGradientStop(it, color()) }
        return if (random.nextBoolean() || !isOpaque) {
            PagePaint.linearGradient(x(), y(), x(), y(), stops, random.nextBoolean())
        } else {
            PagePaint.radialGradient(x(), y(), number(10f, 200f), stops, random.nextBoolean())
        }
    }

    private fun stroke() =
        PageStroke(
            number(1f, 14f),
            PageLineCap.entries.random(random),
            PageLineJoin.entries.random(random),
            number(1f, 10f),
            List(random.nextInt(4)) { number(2f, 25f) },
            number(0f, 20f),
        )
}
