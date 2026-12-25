package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Zlib
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ZlibTest {
    @Test
    fun whatIsCompressedComesBack() =
        Fuzz.run("zlib round trip", 300) { random ->
            val data = ZlibSamples.next(random)
            assertContentEquals(data, Zlib.decompress(Zlib.compress(data), data.size))
        }

    @Test
    fun textAndRunsShrink() {
        val text = "0 0 1 rg 10.5 20.25 m 30 40 l S\n".repeat(1000).encodeToByteArray()
        assertTrue(Zlib.compress(text).size < text.size / 50)
        val noise = Random(1).nextBytes(100_000)
        assertTrue(Zlib.compress(noise).size < noise.size + 100)
    }

    @Test
    fun corruptStreamsAreRefused() =
        Fuzz.run("zlib corrupt", 2000) { random ->
            val stream = Fuzz.mutate(random, Zlib.compress(ZlibSamples.next(random, most = 2000)))
            try {
                assertTrue(Zlib.decompress(stream, 10_000).size <= 10_000)
            } catch (_: IllegalArgumentException) {
                // Its contract
            }
        }

    @Test
    fun aBombStopsAtTheLimit() {
        val bomb = Zlib.compress(ByteArray(5_000_000))
        assertTrue(bomb.size < 20_000)
        assertFailsWith<IllegalArgumentException> { Zlib.decompress(bomb, 1000) }
    }
}

internal object ZlibSamples {
    fun next(
        random: Random,
        most: Int = 80_000,
    ): ByteArray {
        val size = if (random.nextInt(4) == 0) random.nextInt(5) else random.nextInt(most)
        return when (random.nextInt(6)) {
            0 -> random.nextBytes(size)
            1 -> ByteArray(size) { 7 }
            2 -> ByteArray(size) { (random.nextInt(4) + 'a'.code).toByte() }
            // Far repeats, around the window's edge
            3 -> random.nextBytes(32_760 + random.nextInt(20)).let { it + it }
            // Frequencies of a Fibonacci kind make codes as deep as they get
            4 -> ByteArray(size) { random.nextInt().countTrailingZeroBits().toByte() }
            else -> {
                val words = List(20) { random.nextBytes(1 + random.nextInt(300)) }
                var out = ByteArray(0)
                while (out.size < size) out += words[random.nextInt(words.size)]
                out
            }
        }
    }
}
