package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Bytes
import dev.nucleusframework.document.internal.Images
import dev.nucleusframework.document.internal.Zlib
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageTest {
    @Test
    fun damagedImagesAreRefusedOrRead() =
        Fuzz.run("images", 3000) { random ->
            val png = random.nextInt(4) > 0
            val bytes = Fuzz.mutate(random, if (png) TestImages.png(random) else TestImages.JPEG)
            try {
                val image = if (png) Images.png(bytes) else Images.jpeg(bytes)
                if (!image.jpeg) assertEquals(image.width * image.height * image.channels, image.samples.size)
            } catch (_: DocumentImageException) {
                // Its contract
            }
        }

    @Test
    fun everyKindOfPngIsDecoded() =
        Fuzz.run("png kinds", 600) { random ->
            val image = Images.png(TestImages.png(random))
            assertEquals(image.width * image.height * image.channels, image.samples.size)
        }

    @Test
    fun aPngGivesItsPixels() {
        val rgb = byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80, 90, 1, 2, 3)
        // Each row with its filter: left, then up
        val rows = byteArrayOf(1, 10, 20, 30, 30, 30, 30, 2, 60, 60, 60, -39, -48, -57)
        val image = Images.png(TestImages.file(2, 2, 8, 2, false, rows))
        assertContentEquals(rgb, image.samples)
        assertEquals(null, image.alpha)
    }

    @Test
    fun jpegHeadersAreRead() {
        val image = Images.jpeg(TestImages.JPEG)
        assertEquals(listOf(7, 5, 3), listOf(image.width, image.height, image.channels))
        assertFailsWith<DocumentImageException> { Images.jpeg(byteArrayOf(1, 2, 3)) }
    }

    @Test
    fun pixelsMustFitTheSize() {
        assertFailsWith<DocumentImageException> { Images.rgba(2, 2, ByteArray(15)) }
        assertFailsWith<DocumentImageException> { Images.rgba(0, 2, ByteArray(0)) }
        assertFailsWith<DocumentImageException> { Images.rgba(Int.MAX_VALUE, Int.MAX_VALUE, ByteArray(4)) }
    }
}

internal object TestImages {
    /** The header of a 7 × 5 RGB JPEG; its data is of no interest to the writer. */
    val JPEG: ByteArray =
        Bytes()
            .u16(0xFFD8)
            .u16(0xFFE0)
            .u16(16)
            .ascii("JFIF")
            .byte(0)
            .apply { repeat(9) { byte(1) } }
            .u16(0xFFC0)
            .u16(17)
            .byte(8)
            .u16(5)
            .u16(7)
            .byte(3)
            .apply { repeat(9) { byte(1) } }
            .u16(0xFFDA)
            .apply { repeat(40) { byte(it) } }
            .u16(0xFFD9)
            .toByteArray()

    private val KINDS =
        listOf(
            0 to 1,
            0 to 2,
            0 to 4,
            0 to 8,
            0 to 16,
            2 to 8,
            2 to 16,
            3 to 1,
            3 to 2,
            3 to 4,
            3 to 8,
            4 to 8,
            4 to 16,
            6 to 8,
            6 to 16,
        )
    private val CHANNELS = mapOf(0 to 1, 2 to 3, 3 to 1, 4 to 2, 6 to 4)

    /** A valid PNG of any kind, with random pixels and filters. */
    fun png(random: Random): ByteArray {
        val (type, depth) = KINDS[random.nextInt(KINDS.size)]
        val interlaced = random.nextBoolean()
        val width = 1 + random.nextInt(20)
        val height = 1 + random.nextInt(20)
        val rows = Bytes()
        val passes =
            if (interlaced) {
                listOf(
                    listOf(0, 0, 8, 8),
                    listOf(4, 0, 8, 8),
                    listOf(0, 4, 4, 8),
                    listOf(2, 0, 4, 4),
                    listOf(0, 2, 2, 4),
                    listOf(1, 0, 2, 2),
                    listOf(0, 1, 1, 2),
                )
            } else {
                listOf(listOf(0, 0, 1, 1))
            }
        for ((x, y, dx, dy) in passes) {
            val w = (width - x + dx - 1) / dx
            val h = (height - y + dy - 1) / dy
            if (w >
                0
            ) {
                repeat(h) {
                    rows.byte(random.nextInt(5)).bytes(
                        random.nextBytes(
                            (w * CHANNELS.getValue(type) * depth + 7) / 8,
                        ),
                    )
                }
            }
        }
        val extra = Bytes()
        if (type == 3) chunk(extra, "PLTE", random.nextBytes(3 shl depth))
        if (type < 4 && random.nextBoolean()) chunk(extra, "tRNS", random.nextBytes(if (type == 2) 6 else 2))
        return file(width, height, depth, type, interlaced, rows.toByteArray(), extra)
    }

    fun file(
        width: Int,
        height: Int,
        depth: Int,
        type: Int,
        interlaced: Boolean,
        rows: ByteArray,
        extra: Bytes = Bytes(),
    ): ByteArray {
        val out = Bytes().u32(0x89504E47.toInt()).u32(0x0D0A1A0A)
        chunk(
            out,
            "IHDR",
            Bytes()
                .u32(
                    width,
                ).u32(height)
                .byte(depth)
                .byte(type)
                .byte(0)
                .byte(0)
                .byte(if (interlaced) 1 else 0)
                .toByteArray(),
        )
        out.bytes(extra)
        chunk(out, "IDAT", Zlib.compress(rows))
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    /** The checksum is left at zero: the reader does not look at it. */
    private fun chunk(
        out: Bytes,
        tag: String,
        data: ByteArray,
    ) {
        out
            .u32(data.size)
            .ascii(tag)
            .bytes(data)
            .u32(0)
    }
}
