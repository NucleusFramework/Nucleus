package dev.nucleusframework.mediaplayer.subtitle

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

internal actual fun SubtitleBitmap.toImageBitmap(): ImageBitmap =
    Image
        .makeRaster(
            ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL),
            toBgraBytes(),
            width * BYTES_PER_PIXEL,
        ).toComposeImageBitmap()

private const val BYTES_PER_PIXEL = 4
