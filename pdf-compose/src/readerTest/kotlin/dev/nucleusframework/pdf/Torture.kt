package dev.nucleusframework.pdf

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.fail

/** `-PpdfSeed` / `-PpdfIterations` on the JVM, `NUCLEUS_PDF_TORTURE_<NAME>` on iOS. */
internal expect fun tortureSetting(name: String): String?

/** Seeded torture runs: the seed is printed so a failure can be replayed with `-PpdfSeed=<seed>`. */
internal object Torture {
    val seed: Long = tortureSetting("seed")?.toLongOrNull() ?: Random.nextLong()

    /** Scales every scenario's iteration count (`-PpdfIterations`, default 1). */
    val scale: Int = tortureSetting("iterations")?.toIntOrNull()?.coerceAtLeast(1) ?: 1

    fun random(scenario: String): Random {
        println("[torture] pdf-compose $scenario seed=$seed scale=$scale")
        return Random(seed xor scenario.hashCode().toLong())
    }

    fun iterations(base: Int): Int = base * scale
}

/** Asserts [bitmap] is page [page] of [ColoredPdf] [id]: its size and its fill at the centre. */
internal fun assertColoredPage(
    bitmap: ImageBitmap,
    id: Int,
    page: Int,
    width: Int,
    height: Int,
    context: String,
) {
    if (bitmap.width != width || bitmap.height != height) {
        fail("$context: ${bitmap.width}x${bitmap.height}, expected ${width}x$height")
    }
    // Below 4 px a pixel averages the whole page, text included: only the size is checked.
    if (width < 4 || height < 4) return
    val pixel = bitmap.toPixelMap()[width / 2, height / 2]
    val (r, g, b) = ColoredPdf.color(id, page)
    val actual = Triple((pixel.red * 255).toInt(), (pixel.green * 255).toInt(), (pixel.blue * 255).toInt())
    if (abs(actual.first - r) > 3 || abs(actual.second - g) > 3 || abs(actual.third - b) > 3) {
        fail("$context: centre $actual is not doc $id page $page ${Triple(r, g, b)}")
    }
}

/** Which (document, page) of [candidates] painted [bitmap]'s centre, or null. */
internal fun coloredPageOf(
    bitmap: ImageBitmap,
    candidates: List<Pair<Int, Int>>,
): Pair<Int, Int>? {
    if (bitmap.width < 4 || bitmap.height < 4) return candidates.first()
    val pixel = bitmap.toPixelMap()[bitmap.width / 2, bitmap.height / 2]
    val rgb = Triple((pixel.red * 255).toInt(), (pixel.green * 255).toInt(), (pixel.blue * 255).toInt())
    return candidates.firstOrNull { (id, page) ->
        val (r, g, b) = ColoredPdf.color(id, page)
        abs(rgb.first - r) <= 3 && abs(rgb.second - g) <= 3 && abs(rgb.third - b) <= 3
    }
}
