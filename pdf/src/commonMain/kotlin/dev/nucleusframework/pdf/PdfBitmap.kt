package dev.nucleusframework.pdf

/**
 * A rendered page: [width] × [height] pixels in [pixels], 4 bytes each, R,G,B,A, row after
 * row with no padding. Opaque: pages render on white.
 */
public class PdfBitmap(
    /** Width in pixels. */
    public val width: Int,
    /** Height in pixels. */
    public val height: Int,
    /** `width * height * 4` bytes, R,G,B,A. */
    public val pixels: ByteArray,
) {
    init {
        require(width > 0 && height > 0 && pixels.size == width * height * BYTES_PER_PIXEL) {
            "$width x $height pixels need ${width.toLong() * height * BYTES_PER_PIXEL} bytes, not ${pixels.size}"
        }
    }

    /** The pixel at ([x], [y]) as 0xAARRGGBB. */
    @Suppress("MagicNumber") // channel offsets and shifts
    public fun argb(
        x: Int,
        y: Int,
    ): Int {
        require(x in 0 until width && y in 0 until height) { "($x, $y) is outside $width x $height" }
        val i = (y * width + x) * BYTES_PER_PIXEL
        return (byte(i + 3) shl 24) or (byte(i) shl 16) or (byte(i + 1) shl 8) or byte(i + 2)
    }

    @Suppress("MagicNumber")
    private fun byte(index: Int): Int = pixels[index].toInt() and 0xFF

    private companion object {
        const val BYTES_PER_PIXEL = 4
    }
}
