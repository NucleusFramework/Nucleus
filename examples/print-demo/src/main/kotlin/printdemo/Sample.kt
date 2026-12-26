package printdemo

import dev.nucleusframework.document.DocumentFont
import dev.nucleusframework.document.DocumentWriter
import dev.nucleusframework.document.PageCanvas
import dev.nucleusframework.document.PageGradientStop
import dev.nucleusframework.document.PageMatrix
import dev.nucleusframework.document.PagePaint
import dev.nucleusframework.document.PagePath
import dev.nucleusframework.document.PageRectangle
import dev.nucleusframework.document.PageSize
import dev.nucleusframework.document.PageStroke
import dev.nucleusframework.document.state
import java.io.File

/** Pages whose frame and number tell at a glance what a printer did with them. */
internal fun DocumentWriter<PageCanvas>.drawSample() {
    val font = font(systemFont())
    val sizes =
        listOf(
            "A4" to PageSize.A4,
            "A4 lying down" to PageSize.A4.landscape(),
            "B5" to PageSize.millimeters(176f, 250f),
            "A3" to PageSize.A3,
            "A4" to PageSize.A4,
            "A4" to PageSize.A4,
        )
    sizes.forEachIndexed { i, (name, size) -> page(size) { sample(font, "Page ${i + 1}, $name") } }
}

private fun PageCanvas.sample(
    font: DocumentFont,
    title: String,
) {
    val frame = PageRectangle(MARGIN, MARGIN, width - MARGIN, height - MARGIN)
    stroke(PagePath.rectangle(frame), PagePaint.rgb(0x1565C0), PageStroke(2f))
    // From corner to corner: a page that is cut or stretched shows it
    stroke(PagePath.line(MARGIN, MARGIN, width - MARGIN, height - MARGIN), PagePaint.gray(0.7f), PageStroke(0.5f))
    text(font, 28f, 60f, height - 90, title)
    text(font, 11f, 60f, height - 120, "The quick brown fox jumps over the lazy dog, 0123456789.")
    val stops = listOf(PageGradientStop(0f, PagePaint.rgb(0xD32F2F)), PageGradientStop(1f, PagePaint.rgb(0xFBC02D)))
    fill(
        PagePath { roundRectangle(PageRectangle(60f, 60f, 260f, 120f), 12f) },
        PagePaint.linearGradient(60f, 0f, 260f, 0f, stops),
    )
    state {
        transform(PageMatrix.rotate(30f, width / 2, height / 2))
        opacity(0.3f)
        text(font, 60f, width / 2 - 100, height / 2, "Nucleus", PagePaint.rgb(0x2E7D32))
    }
}

private const val MARGIN = 36f

/** A TrueType font every machine of its kind has. */
private fun systemFont(): ByteArray =
    listOf(
        "/System/Library/Fonts/Supplemental/Arial.ttf",
        "C:\\Windows\\Fonts\\arial.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
        "/usr/share/fonts/truetype/ubuntu/Ubuntu[wdth,wght].ttf",
        "/usr/share/fonts/dejavu-sans-fonts/DejaVuSans.ttf",
        "/usr/share/fonts/TTF/DejaVuSans.ttf",
    ).map(::File).first { it.exists() }.readBytes()
