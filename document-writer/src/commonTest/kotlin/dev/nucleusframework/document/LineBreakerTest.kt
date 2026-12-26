package dev.nucleusframework.document

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LineBreakerTest {
    @Test
    fun noOtherBreaksAreMoreEven() =
        Fuzz.run("line breaks", 1500) { random ->
            val words = FloatArray(random.nextInt(12)) { 5f + random.nextInt(40) }
            val width = 50f + random.nextInt(60)
            val indent = if (random.nextBoolean()) 0f else 10f
            val lines = LineBreaker.optimal(words, SPACE, width, indent)
            check(words, lines)
            val best =
                every(
                    words.size,
                ).filter { fits(words, it, width, indent) }.minOfOrNull { cost(words, it, width, indent) }
            if (best != null) assertEquals(best, cost(words, lines, width, indent), 1e-6 * best)
        }

    @Test
    fun longParagraphsKeepEveryWord() =
        Fuzz.run("long paragraphs", 100) { random ->
            val words =
                FloatArray(random.nextInt(3000)) {
                    if (random.nextInt(200) ==
                        0
                    ) {
                        900f
                    } else {
                        random.nextFloat() * 60
                    }
                }
            for (lines in listOf(
                LineBreaker.optimal(words, SPACE, 400f),
                LineBreaker.greedy(words, SPACE, 400f),
            )) {
                check(words, lines)
                for (line in lines) assertTrue(line.first == line.last || width(words, line) <= 400.01f)
            }
        }

    @Test
    fun wordsWithoutWidthAreFine() {
        assertEquals(emptyList(), LineBreaker.optimal(FloatArray(0), 1f, 10f))
        assertEquals(listOf(0..4), LineBreaker.optimal(FloatArray(5), 0f, 10f))
        assertFailsWith<IllegalArgumentException> { LineBreaker.optimal(floatArrayOf(Float.NaN), 1f, 10f) }
        assertFailsWith<IllegalArgumentException> { LineBreaker.greedy(floatArrayOf(-1f), 1f, 10f) }
    }

    private fun check(
        words: FloatArray,
        lines: List<IntRange>,
    ) = assertEquals(words.indices.toList(), lines.flatten())

    private fun width(
        words: FloatArray,
        line: IntRange,
    ) = line.sumOf { words[it].toDouble() } + (line.last - line.first) * SPACE

    private fun fits(
        words: FloatArray,
        lines: List<IntRange>,
        width: Float,
        indent: Float,
    ) = lines.withIndex().all { (i, l) -> width(words, l) <= width - (if (i == 0) indent else 0f) + 0.001 }

    /** What the KDoc promises: squares of how far spaces are from theirs. */
    private fun cost(
        words: FloatArray,
        lines: List<IntRange>,
        width: Float,
        indent: Float,
    ): Double =
        lines.withIndex().sumOf { (i, l) ->
            val slack = width - (if (i == 0) indent else 0f) - width(words, l)
            when {
                i == lines.lastIndex || slack <= 0 -> 1.0
                l.first == l.last -> 1e6
                else -> 1 + (slack / (l.last - l.first) / SPACE).let { it * it }
            }
        }

    /** Every way to cut [n] words into lines. */
    private fun every(n: Int): List<List<IntRange>> {
        if (n == 0) return listOf(emptyList())
        return (0 until (1 shl (n - 1))).map { cuts ->
            val lines = ArrayList<IntRange>()
            var from = 0
            for (i in 0 until n) {
                if (i == n - 1 || cuts and (1 shl i) != 0) {
                    lines += from..i
                    from = i + 1
                }
            }
            lines
        }
    }

    private companion object {
        const val SPACE = 4f
    }
}
