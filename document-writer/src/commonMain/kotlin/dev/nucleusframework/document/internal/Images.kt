// Parsers: each check names what is wrong; JPEG markers, PNG chunks and channel arithmetic.
@file:Suppress("ThrowsCount", "LoopWithTooManyJumpStatements", "MagicNumber")

package dev.nucleusframework.document.internal

import dev.nucleusframework.document.DocumentImageException
import kotlin.math.abs

/** An image ready for the file: raw samples to deflate, or a JPEG as it is. */
internal class ImageData(
    val width: Int,
    val height: Int,
    val channels: Int,
    val samples: ByteArray,
    val jpeg: Boolean = false,
    /** CMYK JPEGs by Adobe store the inks upside down. */
    val inverted: Boolean = false,
    /** One byte per pixel, null when all is opaque. */
    val alpha: ByteArray? = null,
)

internal object Images {
    /** 2^28 pixels: 1 GB of RGBA, past what one array can take on every platform. */
    private const val MAX_PIXELS = 1L shl 28

    fun checkSize(
        width: Int,
        height: Int,
    ) {
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS) {
            throw DocumentImageException("An image cannot be $width × $height")
        }
    }

    /** R,G,B,A samples, not premultiplied: grays lose their color channels, opaque images their alpha. */
    fun rgba(
        width: Int,
        height: Int,
        rgba: ByteArray,
    ): ImageData {
        checkSize(width, height)
        val pixels = width * height
        if (rgba.size.toLong() != pixels * 4L) {
            throw DocumentImageException("A $width × $height image needs ${pixels * 4L} bytes, got ${rgba.size}")
        }
        var gray = true
        var opaque = true
        for (i in 0 until pixels) {
            val at = i * 4
            if (gray && (rgba[at] != rgba[at + 1] || rgba[at] != rgba[at + 2])) gray = false
            if (opaque && rgba[at + 3] != (-1).toByte()) opaque = false
            if (!gray && !opaque) break
        }
        val channels = if (gray) 1 else 3
        val samples = ByteArray(pixels * channels)
        for (i in 0 until pixels) for (c in 0 until channels) samples[i * channels + c] = rgba[i * 4 + c]
        return ImageData(
            width,
            height,
            channels,
            samples,
            alpha =
                if (opaque) {
                    null
                } else {
                    ByteArray(pixels) {
                        rgba[
                            it * 4 +
                                3,
                        ]
                    }
                },
        )
    }

    /** Reads what the file needs of a JPEG's header; its data goes in unchanged. */
    @Suppress("CyclomaticComplexMethod") // One branch per marker.
    fun jpeg(bytes: ByteArray): ImageData {
        fun u8(at: Int): Int =
            if (at <
                bytes.size
            ) {
                bytes[at].toInt() and 0xFF
            } else {
                throw DocumentImageException("The JPEG is truncated")
            }

        fun u16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)
        if (bytes.size < 4 || u16(0) != 0xFFD8) throw DocumentImageException("Not a JPEG")
        var at = 2
        var adobe = false
        while (true) {
            if (u8(at) != 0xFF) throw DocumentImageException("The JPEG has a malformed marker")
            while (u8(at) == 0xFF) at++
            val marker = u8(at++)
            if (marker == 0xD9 || marker == 0xDA) throw DocumentImageException("The JPEG has no size")
            if (marker == 0x01 || marker in 0xD0..0xD7) continue
            val length = u16(at)
            if (length < 2) throw DocumentImageException("The JPEG has a malformed segment")
            if (marker == 0xEE &&
                length >= 14 &&
                "Adobe".indices.all { u8(at + 2 + it) == "Adobe"[it].code }
            ) {
                adobe = true
            }
            if (marker in 0xC0..0xCF && marker !in listOf(0xC4, 0xC8, 0xCC)) {
                if (marker > 0xC2) throw DocumentImageException("The JPEG is of a kind PDF readers do not decode")
                if (u8(at + 2) !=
                    8
                ) {
                    throw DocumentImageException("The JPEG has ${u8(at + 2)} bits per channel instead of 8")
                }
                val height = u16(at + 3)
                val width = u16(at + 5)
                val channels = u8(at + 7)
                checkSize(width, height)
                if (channels !in listOf(1, 3, 4)) throw DocumentImageException("The JPEG has $channels channels")
                return ImageData(width, height, channels, bytes, jpeg = true, inverted = adobe && channels == 4)
            }
            at += length
        }
    }

    /**
     * [bytes], a JPEG [jpeg] accepts, saying one pixel is a 96th of an inch: readers of XPS place an image by the size
     * it claims, in any of the places a JPEG can.
     */
    @Suppress("CyclomaticComplexMethod") // One branch per marker.
    fun jpegAt96Dpi(bytes: ByteArray): ByteArray {
        fun u8(at: Int): Int = bytes[at].toInt() and 0xFF

        fun says(
            at: Int,
            name: String,
        ) = at + name.length <= bytes.size && name.indices.all { u8(at + it) == name[it].code }

        val out = Bytes(bytes.size)
        out.bytes(bytes, 0, 2)
        var at = 2
        while (at + 4 <= bytes.size && u8(at) == 0xFF) {
            val marker = u8(at + 1)
            // Fill bytes, or markers without a length
            if (marker == 0xFF || marker == 0x01 || marker in 0xD0..0xD7) {
                out.byte(0xFF)
                at++
                if (marker != 0xFF) out.byte(bytes[at++].toInt())
                continue
            }
            val end = at + 2 + (u8(at + 2) shl 8 or u8(at + 3))
            if (marker == 0xDA || end > bytes.size) break
            val isResolution = marker == 0xE1 && says(at + 4, "Exif") || marker == 0xED && says(at + 4, "Photoshop")
            if (!isResolution) {
                out.bytes(bytes, at, end)
                if (marker == 0xE0 && says(at + 4, "JFIF") && end - at >= 16) {
                    val density = out.size - (end - at) + 11
                    byteArrayOf(1, 0, 96, 0, 96).copyInto(out.data, density)
                }
            }
            at = end
        }
        return out.bytes(bytes, at, bytes.size).toByteArray()
    }

    /** [data], which is not a JPEG, as a PNG. */
    fun toPng(data: ImageData): ByteArray {
        val alpha = data.alpha
        val channels = data.channels + if (alpha == null) 0 else 1
        val rows = Bytes(data.height * (data.width * channels + 1))
        for (y in 0 until data.height) {
            rows.byte(0)
            val row = y * data.width
            if (alpha == null) {
                rows.bytes(data.samples, row * channels, (row + data.width) * channels)
                continue
            }
            for (i in row until row + data.width) {
                for (c in 0 until data.channels) rows.byte(data.samples[i * data.channels + c].toInt())
                rows.byte(alpha[i].toInt())
            }
        }
        val out = Bytes(rows.size / 2)
        out.u32(0x89504E47.toInt()).u32(0x0D0A1A0A)

        fun chunk(
            tag: String,
            content: ByteArray,
        ) {
            out.u32(content.size)
            val from = out.size
            out.ascii(tag).bytes(content)
            out.u32(Crc32.of(out.data, out.size, from))
        }
        val colorType = (if (data.channels == 1) 0 else 2) + if (alpha == null) 0 else 4
        val header =
            Bytes()
                .u32(data.width)
                .u32(data.height)
                .byte(8)
                .byte(colorType)
        chunk(
            "IHDR",
            header
                .byte(0)
                .byte(0)
                .byte(0)
                .toByteArray(),
        )
        chunk("IDAT", Zlib.compress(rows.data, rows.size))
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    fun png(bytes: ByteArray): ImageData =
        try {
            Png(bytes).decode()
        } catch (e: DocumentImageException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw DocumentImageException("The PNG is corrupt: ${e.message}", e)
        }
}

/** A PNG decoder: every color type and depth, interlaced or not, transparency included. */
private class Png(
    private val bytes: ByteArray,
) {
    private var width = 0
    private var height = 0
    private var depth = 0
    private var colorType = 0
    private var interlaced = false
    private var palette: ByteArray? = null
    private var transparency: ByteArray? = null

    private fun u8(at: Int): Int =
        if (at <
            bytes.size
        ) {
            bytes[at].toInt() and 0xFF
        } else {
            throw DocumentImageException("The PNG is truncated")
        }

    private fun u32(at: Int): Long =
        (u8(at).toLong() shl 24) or (u8(at + 1).toLong() shl 16) or (u8(at + 2).toLong() shl 8) or u8(at + 3).toLong()

    fun decode(): ImageData {
        if (SIGNATURE.indices.any { u8(it) != SIGNATURE[it] }) throw DocumentImageException("Not a PNG")
        val compressed = Bytes()
        var at = 8
        while (at < bytes.size) {
            val length = u32(at)
            if (length > bytes.size - at - 12L) throw DocumentImageException("The PNG is truncated")
            val from = at + 8
            val to = from + length.toInt()
            val tag = CharArray(4) { u8(at + 4 + it).toChar() }.concatToString()
            if (width == 0 && tag != "IHDR") throw DocumentImageException("The PNG has no header")
            when (tag) {
                "IHDR" -> header(from, to)
                "PLTE" -> palette = bytes.copyOfRange(from, to)
                "tRNS" -> transparency = bytes.copyOfRange(from, to)
                "IDAT" -> compressed.bytes(bytes, from, to)
                "IEND" -> break
            }
            at = to + 4
        }
        if (width == 0) throw DocumentImageException("The PNG has no header")
        if (colorType == 3 && palette == null) throw DocumentImageException("The PNG has no palette")
        return image(compressed.toByteArray())
    }

    private fun header(
        at: Int,
        to: Int,
    ) {
        if (to - at < 13 || width != 0) throw DocumentImageException("The PNG has a malformed header")
        val w = u32(at)
        val h = u32(at + 4)
        if (w > Int.MAX_VALUE || h > Int.MAX_VALUE) throw DocumentImageException("An image cannot be $w × $h")
        Images.checkSize(w.toInt(), h.toInt())
        width = w.toInt()
        height = h.toInt()
        depth = u8(at + 8)
        colorType = u8(at + 9)
        val depths =
            when (colorType) {
                0 -> listOf(1, 2, 4, 8, 16)
                3 -> listOf(1, 2, 4, 8)
                2, 4, 6 -> listOf(8, 16)
                else -> emptyList()
            }
        if (depth !in depths || u8(at + 12) > 1) throw DocumentImageException("The PNG has a malformed header")
        interlaced = u8(at + 12) == 1
    }

    private val sourceChannels: Int get() = CHANNELS[colorType]

    private fun rowBytes(pixels: Int): Int = ((pixels.toLong() * sourceChannels * depth + 7) / 8).toInt()

    @Suppress("DestructuringDeclarationWithTooManyEntries") // A pass: x, y and their steps.
    private fun image(compressed: ByteArray): ImageData {
        val passes = if (interlaced) ADAM7 else listOf(intArrayOf(0, 0, 1, 1))
        val sizes = passes.map { (x, y, dx, dy) -> (width - x + dx - 1) / dx to (height - y + dy - 1) / dy }
        val total = sizes.sumOf { (w, h) -> if (w == 0) 0L else h * (rowBytes(w) + 1L) }
        if (total > MAX_RAW) throw DocumentImageException("The PNG is too large")
        val raw = Zlib.decompress(compressed, total.toInt())
        if (raw.size < total) throw DocumentImageException("The PNG's pixels are truncated")

        val outChannels = if (colorType == 0 || colorType == 4) 1 else 3
        val pixels = width * height
        val samples = ByteArray(pixels * outChannels)
        val alpha = if (colorType >= 4 || transparency != null) ByteArray(pixels) else null
        var at = 0
        passes.forEachIndexed { p, (x0, y0, dx, dy) ->
            val (w, h) = sizes[p]
            if (w == 0) return@forEachIndexed
            val bytesPerRow = rowBytes(w)
            var above = ByteArray(bytesPerRow)
            for (row in 0 until h) {
                val line = raw.copyOfRange(at + 1, at + 1 + bytesPerRow)
                unfilter(raw[at].toInt(), line, above)
                at += bytesPerRow + 1
                for (i in 0 until w) pixel(line, i, (y0 + row * dy) * width + x0 + i * dx, outChannels, samples, alpha)
                above = line
            }
        }
        return ImageData(
            width,
            height,
            outChannels,
            samples,
            alpha =
                alpha?.takeIf { a ->
                    a.any { it != (-1).toByte() }
                },
        )
    }

    private fun unfilter(
        filter: Int,
        line: ByteArray,
        above: ByteArray,
    ) {
        if (filter !in 0..4) throw DocumentImageException("The PNG has an unknown filter")
        if (filter == 0) return
        val step = maxOf(1, sourceChannels * depth / 8)
        for (i in line.indices) {
            val left = if (i >= step) line[i - step].toInt() and 0xFF else 0
            val up = above[i].toInt() and 0xFF
            val corner = if (i >= step) above[i - step].toInt() and 0xFF else 0
            val predicted =
                when (filter) {
                    1 -> left
                    2 -> up
                    3 -> (left + up) / 2
                    else -> paeth(left, up, corner)
                }
            line[i] = (line[i] + predicted).toByte()
        }
    }

    private fun paeth(
        a: Int,
        b: Int,
        c: Int,
    ): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return if (pa <= pb && pa <= pc) {
            a
        } else if (pb <= pc) {
            b
        } else {
            c
        }
    }

    /** Sample [n] of [line], at its own depth. */
    private fun sample(
        line: ByteArray,
        n: Int,
    ): Int =
        when (depth) {
            8 -> line[n].toInt() and 0xFF
            16 -> ((line[2 * n].toInt() and 0xFF) shl 8) or (line[2 * n + 1].toInt() and 0xFF)
            else -> (line[n * depth / 8].toInt() shr (8 - depth - n * depth % 8)) and ((1 shl depth) - 1)
        }

    private fun eightBits(sample: Int): Byte =
        when (depth) {
            16 -> sample shr 8
            else -> sample * 255 / ((1 shl depth) - 1)
        }.toByte()

    private fun pixel(
        line: ByteArray,
        i: Int,
        to: Int,
        outChannels: Int,
        samples: ByteArray,
        alpha: ByteArray?,
    ) {
        val hidden = transparency
        if (colorType == 3) {
            val index = sample(line, i)
            val colors = palette!!
            if (index * 3 + 2 >= colors.size) throw DocumentImageException("The PNG uses a color outside its palette")
            for (c in 0 until 3) samples[to * 3 + c] = colors[index * 3 + c]
            if (alpha != null) alpha[to] = if (hidden != null && index < hidden.size) hidden[index] else -1
            return
        }
        val first = i * sourceChannels
        for (c in 0 until outChannels) samples[to * outChannels + c] = eightBits(sample(line, first + c))
        if (alpha == null) return
        alpha[to] =
            if (colorType >= 4) {
                eightBits(sample(line, first + outChannels))
            } else {
                // One color, at full depth, stands for nothing
                val key = hidden!!
                if (key.size <
                    2 * outChannels
                ) {
                    throw DocumentImageException("The PNG has a malformed transparent color")
                }
                val same =
                    (0 until outChannels).all { c ->
                        sample(line, first + c) ==
                            ((key[2 * c].toInt() and 0xFF) shl 8 or (key[2 * c + 1].toInt() and 0xFF))
                    }
                if (same) 0 else -1
            }
    }

    private companion object {
        val SIGNATURE = intArrayOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val CHANNELS = intArrayOf(1, 0, 3, 1, 2, 0, 4)
        const val MAX_RAW = Int.MAX_VALUE - 1024L

        /** x, y, and the steps of each pass. */
        val ADAM7 =
            listOf(
                intArrayOf(0, 0, 8, 8),
                intArrayOf(4, 0, 8, 8),
                intArrayOf(0, 4, 4, 8),
                intArrayOf(2, 0, 4, 4),
                intArrayOf(0, 2, 2, 4),
                intArrayOf(1, 0, 2, 2),
                intArrayOf(0, 1, 1, 2),
            )
    }
}
