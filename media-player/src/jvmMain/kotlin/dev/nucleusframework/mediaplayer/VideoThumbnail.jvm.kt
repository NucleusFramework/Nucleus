package dev.nucleusframework.mediaplayer

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.nucleusframework.mediaplayer.desktop.decodeVideoFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface

/** Decodes the frame of [uri] containing [positionMs]: see the common declaration. */
public actual suspend fun loadVideoThumbnail(
    uri: String,
    positionMs: Long,
    maxSize: Int,
    headers: Map<String, String>,
): ImageBitmap? =
    withContext(Dispatchers.IO) {
        val frame = decodeVideoFrame(uri, positionMs.coerceAtLeast(0), headers) ?: return@withContext null
        argbThumbnail(frame.width, frame.height, frame.argb, maxSize)
    }

/** [argb] ([width] × [height], row by row) scaled to fit [maxSize] with linear sampling. */
@Suppress("MagicNumber") // the byte offsets and masks of a BGRA pixel
internal fun argbThumbnail(
    width: Int,
    height: Int,
    argb: IntArray,
    maxSize: Int,
): ImageBitmap {
    val bytes = ByteArray(width * height * 4)
    for (i in argb.indices) {
        val p = argb[i]
        bytes[i * 4] = (p and 0xFF).toByte() // B
        bytes[i * 4 + 1] = (p shr 8 and 0xFF).toByte() // G
        bytes[i * 4 + 2] = (p shr 16 and 0xFF).toByte() // R
        bytes[i * 4 + 3] = 0xFF.toByte()
    }
    val source =
        Image.makeRaster(
            ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE),
            bytes,
            width * 4,
        )
    val (w, h) = fitThumbnail(width, height, maxSize)
    if (w == width && h == height) return source.toComposeImageBitmap()
    val surface = Surface.makeRasterN32Premul(w, h)
    surface.canvas.drawImageRect(
        source,
        Rect.makeWH(width.toFloat(), height.toFloat()),
        Rect.makeWH(w.toFloat(), h.toFloat()),
        SamplingMode.LINEAR,
        null,
        true,
    )
    return surface.makeImageSnapshot().toComposeImageBitmap()
}
