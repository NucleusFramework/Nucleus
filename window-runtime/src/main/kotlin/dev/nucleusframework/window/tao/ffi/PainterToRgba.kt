@file:Suppress("MagicNumber")

package dev.nucleusframework.window.tao.ffi

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.nucleusframework.window.tao.scene.ensureSkikoComposeBackend
import kotlin.math.roundToInt

/**
 * Rasterises a [Painter] into a row-major RGBA byte array suitable for
 * `tao::window::Icon::from_rgba`: premultiplied, or straight alpha when
 * [premultiplied] is `false` (what Windows takes). Returns `null` if the
 * painter has no intrinsic size — Tao requires explicit dimensions.
 */
internal fun Painter.toRgbaIcon(
    sizePx: Int = 64,
    premultiplied: Boolean = true,
): Triple<Int, Int, ByteArray>? {
    // May run before any scene exists (window / tray icon at startup).
    ensureSkikoComposeBackend()
    val bitmap = ImageBitmap(sizePx, sizePx, ImageBitmapConfig.Argb8888)
    val canvas = Canvas(bitmap)
    val drawScope = CanvasDrawScope()
    drawScope.draw(
        density = Density(1f),
        layoutDirection = LayoutDirection.Ltr,
        canvas = canvas,
        size = Size(sizePx.toFloat(), sizePx.toFloat()),
    ) {
        with(this@toRgbaIcon) {
            draw(size = Size(sizePx.toFloat(), sizePx.toFloat()))
        }
    }
    val pixelMap = bitmap.toPixelMap()
    val out = ByteArray(sizePx * sizePx * 4)
    var i = 0
    for (y in 0 until sizePx) {
        for (x in 0 until sizePx) {
            val color = pixelMap[x, y]
            val a = color.alpha
            if (premultiplied) {
                // Compose `Color` is straight (non-premultiplied). Tao expects
                // premultiplied RGBA off Windows — multiply each channel by alpha.
                out[i++] = (color.red * a * 255f).toInt().coerceIn(0, 255).toByte()
                out[i++] = (color.green * a * 255f).toInt().coerceIn(0, 255).toByte()
                out[i++] = (color.blue * a * 255f).toInt().coerceIn(0, 255).toByte()
                out[i++] = (a * 255f).toInt().coerceIn(0, 255).toByte()
            } else {
                // Straight RGBA, rounded so a channel comes back as drawn.
                out[i++] = (color.red * 255f).roundToInt().coerceIn(0, 255).toByte()
                out[i++] = (color.green * 255f).roundToInt().coerceIn(0, 255).toByte()
                out[i++] = (color.blue * 255f).roundToInt().coerceIn(0, 255).toByte()
                out[i++] = (a * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
        }
    }
    return Triple(sizePx, sizePx, out)
}
