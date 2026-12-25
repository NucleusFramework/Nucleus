package dev.nucleusframework.document

/**
 * Chooses where a paragraph's lines break, from the widths of its words: arithmetic only, for
 * those who shape words themselves and draw lines with [PageCanvas.glyphs].
 */
public object LineBreaker {
    /**
     * Lines of words from [words]' indices, whose spaces are the most even over the whole
     * paragraph (Knuth and Plass's idea, without hyphenation): a word may go down a line to spare
     * the next one a hole. The last line is free. [firstIndent] is taken off the first line.
     *
     * A word wider than [lineWidth] gets a line of its own and overflows it.
     */
    public fun optimal(
        words: FloatArray,
        spaceWidth: Float,
        lineWidth: Float,
        firstIndent: Float = 0f,
    ): List<IntRange> {
        check(words, spaceWidth, lineWidth, firstIndent)
        val n = words.size
        // The least cost of setting words from i on, and where its first line ends
        val cost = DoubleArray(n + 1)
        val end = IntArray(n + 1)
        for (from in n - 1 downTo 0) {
            val room = lineWidth - if (from == 0) firstIndent else 0f
            var best = Double.POSITIVE_INFINITY
            var width = 0.0
            for (to in from until n) {
                width += words[to] + if (to > from) spaceWidth else 0f
                if (width > room + TOLERANCE && to > from) break
                val total = badness(to - from, room - width, spaceWidth, isLast = to == n - 1) + cost[to + 1]
                // Equal costs: the longer line first
                if (total <= best) {
                    best = total
                    end[from] = to + 1
                }
            }
            cost[from] = best
        }
        val lines = ArrayList<IntRange>()
        var at = 0
        while (at < n) {
            lines += at until end[at]
            at = end[at]
        }
        return lines
    }

    /** Fills each line before the next: quicker, less even. Same arguments as [optimal]. */
    public fun greedy(
        words: FloatArray,
        spaceWidth: Float,
        lineWidth: Float,
        firstIndent: Float = 0f,
    ): List<IntRange> {
        check(words, spaceWidth, lineWidth, firstIndent)
        val lines = ArrayList<IntRange>()
        var from = 0
        var width = 0.0
        for (i in words.indices) {
            val room = lineWidth - if (lines.isEmpty()) firstIndent else 0f
            val with = width + words[i] + if (i > from) spaceWidth else 0f
            if (i > from && with > room + TOLERANCE) {
                lines += from until i
                from = i
                width = words[i].toDouble()
            } else {
                width = with
            }
        }
        if (words.isNotEmpty()) lines += from..words.lastIndex
        return lines
    }

    /** How far the spaces of a line are from their own width: its square, plus one per line. */
    private fun badness(
        spaces: Int,
        slack: Double,
        spaceWidth: Float,
        isLast: Boolean,
    ): Double {
        if (isLast || slack <= 0) return 1.0
        // A lone word cannot be stretched: the worst line there is
        if (spaces == 0) return LONE_WORD
        val stretch = slack / spaces / maxOf(spaceWidth, MIN_SPACE)
        return minOf(LONE_WORD, 1 + stretch * stretch)
    }

    private fun check(
        words: FloatArray,
        spaceWidth: Float,
        lineWidth: Float,
        firstIndent: Float,
    ) {
        positive(lineWidth, "lineWidth")
        for (w in words) require(coordinate(w, "A word's width") >= 0f) { "A word's width cannot be negative, was $w" }
        require(coordinate(spaceWidth, "spaceWidth") >= 0f) { "spaceWidth cannot be negative, was $spaceWidth" }
        require(coordinate(firstIndent, "firstIndent") < lineWidth) { "firstIndent leaves no room, was $firstIndent" }
    }

    /** Sums of widths are not exact: a line that fits to this near fits. */
    private const val TOLERANCE = 0.001
    private const val MIN_SPACE = 0.01f
    private const val LONE_WORD = 1e6
}
