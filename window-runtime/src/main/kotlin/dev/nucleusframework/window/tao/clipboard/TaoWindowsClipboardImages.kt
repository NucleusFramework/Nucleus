// Byte offsets and sizes of the Win32 bitmap headers (BITMAPINFOHEADER,
// BITMAPV5HEADER) are the format itself; naming each one would not help.
@file:Suppress("MagicNumber")

package dev.nucleusframework.window.tao.clipboard

import dev.nucleusframework.internal.nojavadesktop.NoJavaDesktopHooks
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO

// ── CF_DIB / CF_DIBV5 ───────────────────────────────────────────────────────
// A packed DIB is a BMP file without its 14-byte BITMAPFILEHEADER, so reading
// one is prepending that header and handing it to ImageIO's BMP reader (which
// knows every header version, bit depth, bitfields and top-down rows). Without
// java.desktop (noJavaDesktop), Skia's BMP and PNG codecs do the same work.

private const val BITMAPFILEHEADER_SIZE = 14
private const val BITMAPINFOHEADER_SIZE = 40
private const val BITMAPV5HEADER_SIZE = 124
private const val BI_RGB = 0
private const val BI_BITFIELDS = 3
private const val BI_ALPHABITFIELDS = 6
private const val LCS_SRGB = 0x73524742
private const val LCS_GM_IMAGES = 4

/** Decodes a packed DIB (CF_DIB / CF_DIBV5); null when malformed. */
internal fun decodeDib(dib: ByteArray): BufferedImage? =
    if (NoJavaDesktopHooks.isAbsent) null else decodeDibWithImageIo(dib)

private fun decodeDibWithImageIo(dib: ByteArray): BufferedImage? =
    bmpFile(dib)?.let { file -> runCatching { ImageIO.read(ByteArrayInputStream(file)) }.getOrNull() }

/** PNG bytes of a packed DIB, by Skia alone; null when malformed. */
internal fun dibToPng(dib: ByteArray): ByteArray? =
    bmpFile(dib)?.let { file ->
        runCatching {
            Image.makeFromEncoded(file).use { image ->
                image.encodeToData(EncodedImageFormat.PNG)?.use { it.bytes }
            }
        }.getOrNull()
    }

/** The BMP file of a packed DIB; null when its header is malformed. */
private fun bmpFile(dib: ByteArray): ByteArray? {
    if (dib.size < BITMAPINFOHEADER_SIZE) return null
    val header = ByteBuffer.wrap(dib).order(ByteOrder.LITTLE_ENDIAN)
    val headerSize = header.getInt(0)
    if (headerSize < BITMAPINFOHEADER_SIZE || headerSize > dib.size) return null
    val width = header.getInt(4)
    val height = header.getInt(8)
    val bitCount = header.getShort(14).toInt()
    val compression = header.getInt(16)
    val colorsUsed = header.getInt(32)
    if (width <= 0 || height == 0 || bitCount <= 0) return null

    val masksAfterHeader =
        when {
            compression != BI_BITFIELDS && compression != BI_ALPHABITFIELDS -> 0
            headerSize == BITMAPINFOHEADER_SIZE -> if (compression == BI_BITFIELDS) 12 else 16
            else -> 0
        }
    val colorTable = if (bitCount <= 8) (if (colorsUsed > 0) colorsUsed else 1 shl bitCount) * 4 else colorsUsed * 4
    var pixelOffset = headerSize + masksAfterHeader + colorTable
    val stride = ((width.toLong() * bitCount + 31) / 32) * 4
    val imageSize = stride * kotlin.math.abs(height.toLong())
    // Some writers append the three masks after a V4 / V5 header too, though
    // the masks are part of the header. Skip them when they are there.
    if (headerSize > BITMAPINFOHEADER_SIZE &&
        compression == BI_BITFIELDS &&
        dib.size >= pixelOffset + 12 + imageSize &&
        (0 until 12).all { dib[pixelOffset + it] == dib[BITMAPINFOHEADER_SIZE + it] }
    ) {
        pixelOffset += 12
    }
    if (compression == BI_RGB && pixelOffset + imageSize > dib.size) return null

    val file = ByteArray(BITMAPFILEHEADER_SIZE + dib.size)
    ByteBuffer
        .wrap(file)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put('B'.code.toByte())
        .put('M'.code.toByte())
        .putInt(file.size)
        .putInt(0)
        .putInt(BITMAPFILEHEADER_SIZE + pixelOffset)
    dib.copyInto(file, BITMAPFILEHEADER_SIZE)
    return file
}

/**
 * Encodes [image] as a bottom-up 32-bit CF_DIBV5 with straight (not
 * premultiplied) alpha in BI_BITFIELDS masks — what Office, Paint and browsers
 * read with transparency. Windows synthesizes CF_DIB / CF_BITMAP from it.
 */
internal fun encodeDibV5(image: BufferedImage): ByteArray =
    encodeDibV5(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))

/** [encodeDibV5] of PNG bytes, decoded by Skia alone; null when malformed. */
internal fun pngToDibV5(png: ByteArray): ByteArray? =
    runCatching {
        Image.makeFromEncoded(png).use { image ->
            Bitmap().use { bitmap ->
                val info = ImageInfo(image.width, image.height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL)
                check(bitmap.allocPixels(info) && image.readPixels(bitmap))
                val pixels = IntArray(image.width * image.height)
                ByteBuffer
                    .wrap(checkNotNull(bitmap.readPixels()))
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asIntBuffer()
                    .get(pixels)
                encodeDibV5(image.width, image.height, pixels)
            }
        }
    }.getOrNull()

/** [pixels]: straight-alpha ARGB ints, top row first. */
private fun encodeDibV5(
    width: Int,
    height: Int,
    pixels: IntArray,
): ByteArray {
    val buffer = ByteBuffer.allocate(BITMAPV5HEADER_SIZE + width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
    buffer
        .putInt(BITMAPV5HEADER_SIZE)
        .putInt(width)
        .putInt(height)
        .putShort(1)
        .putShort(32)
        .putInt(BI_BITFIELDS)
        .putInt(width * height * 4)
        .putInt(0)
        .putInt(0)
        .putInt(0)
        .putInt(0)
        .putInt(0x00FF0000)
        .putInt(0x0000FF00)
        .putInt(0x000000FF)
        .putInt(0xFF000000.toInt())
        .putInt(LCS_SRGB)
    buffer.position(buffer.position() + 36 + 12) // CIEXYZTRIPLE endpoints + gamma: unused for sRGB
    buffer
        .putInt(LCS_GM_IMAGES)
        .putInt(0)
        .putInt(0)
        .putInt(0)
    for (y in height - 1 downTo 0) {
        val row = y * width
        for (x in 0 until width) buffer.putInt(pixels[row + x]) // ARGB int, little-endian = B G R A
    }
    return buffer.array()
}
