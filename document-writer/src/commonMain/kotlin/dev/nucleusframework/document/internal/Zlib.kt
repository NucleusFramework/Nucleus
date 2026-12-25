// The match loops of LZ77; RFC 1950 / 1951 tables and bit widths.
@file:Suppress("LoopWithTooManyJumpStatements", "MagicNumber")

package dev.nucleusframework.document.internal

/**
 * zlib streams (RFC 1950, RFC 1951) in common Kotlin: Kotlin has no compression for all of the
 * module's targets, and one implementation gives the same file on each of them.
 */
internal object Zlib {
    fun compress(
        data: ByteArray,
        size: Int = data.size,
    ): ByteArray {
        val out = BitWriter(Bytes(size / 3 + 64))
        out.bytes.byte(0x78).byte(0x9C)
        Deflater(data, size, out).run()
        out.flush()
        out.bytes.u32(adler32(data, size))
        return out.bytes.toByteArray()
    }

    /**
     * Inflates [data]; throws [IllegalArgumentException] for a corrupt stream or one that gives
     * more than [limit] bytes (a small file can claim gigabytes).
     */
    fun decompress(
        data: ByteArray,
        limit: Int,
    ): ByteArray {
        require(data.size >= 6) { "The zlib stream is truncated" }
        val cmf = data[0].toInt() and 0xFF
        val flags = data[1].toInt() and 0xFF
        require(cmf and 15 == 8 && (cmf * 256 + flags) % 31 == 0 && flags and 32 == 0) { "Not a zlib stream" }
        return Inflater(data, 2, limit).run().toByteArray()
    }

    private fun adler32(
        data: ByteArray,
        size: Int,
    ): Int {
        var a = 1
        var b = 0
        var i = 0
        while (i < size) {
            // As many bytes as a signed sum can take before the remainder
            val end = minOf(size, i + 3800)
            while (i < end) {
                a += data[i++].toInt() and 0xFF
                b += a
            }
            a %= 65521
            b %= 65521
        }
        return (b shl 16) or a
    }

    val LENGTH_BASE =
        intArrayOf(
            3,
            4,
            5,
            6,
            7,
            8,
            9,
            10,
            11,
            13,
            15,
            17,
            19,
            23,
            27,
            31,
            35,
            43,
            51,
            59,
            67,
            83,
            99,
            115,
            131,
            163,
            195,
            227,
            258,
        )
    val LENGTH_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
    val DISTANCE_BASE =
        intArrayOf(
            1,
            2,
            3,
            4,
            5,
            7,
            9,
            13,
            17,
            25,
            33,
            49,
            65,
            97,
            129,
            193,
            257,
            385,
            513,
            769,
            1025,
            1537,
            2049,
            3073,
            4097,
            6145,
            8193,
            12289,
            16385,
            24577,
        )
    val DISTANCE_EXTRA =
        intArrayOf(
            0,
            0,
            0,
            0,
            1,
            1,
            2,
            2,
            3,
            3,
            4,
            4,
            5,
            5,
            6,
            6,
            7,
            7,
            8,
            8,
            9,
            9,
            10,
            10,
            11,
            11,
            12,
            12,
            13,
            13,
        )
    val CODE_LENGTH_ORDER = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)
}

private class BitWriter(
    val bytes: Bytes,
) {
    private var held = 0L
    private var count = 0

    fun bits(
        value: Int,
        length: Int,
    ) {
        held = held or (value.toLong() shl count)
        count += length
        while (count >= 8) {
            bytes.byte(held.toInt())
            held = held ushr 8
            count -= 8
        }
    }

    fun flush() {
        if (count > 0) bytes.byte(held.toInt())
        held = 0
        count = 0
    }
}

/** Lazy LZ77 over hash chains, written as dynamic Huffman blocks (or stored ones, when smaller). */
@Suppress("ComplexCondition")
private class Deflater(
    private val data: ByteArray,
    private val size: Int,
    private val out: BitWriter,
) {
    private val head = IntArray(HASH_SIZE) { -1 }
    private val previous = IntArray(WINDOW)

    // One symbol per entry: a literal, or a length (high bits) and a distance (low 16)
    private val symbols = IntArray(BLOCK_SYMBOLS)
    private var symbolCount = 0
    private var blockStart = 0

    private var matchDistance = 0

    fun run() {
        var at = 0
        var inserted = 0

        fun insertUpTo(end: Int) {
            while (inserted < end) {
                if (inserted + 2 < size) {
                    val h = hash(inserted)
                    previous[inserted and (WINDOW - 1)] = head[h]
                    head[h] = inserted
                }
                inserted++
            }
        }
        while (at < size) {
            var length = longestMatch(at)
            var distance = matchDistance
            insertUpTo(at + 1)
            // Lazy: a longer match one byte further is worth a literal
            while (length in MIN_MATCH until LAZY_ENOUGH && at + 1 < size) {
                val next = longestMatch(at + 1)
                if (next <= length) break
                literal(at)
                at++
                length = next
                distance = matchDistance
                insertUpTo(at + 1)
                if (symbolCount >= BLOCK_SYMBOLS - 1) block(at, last = false)
            }
            if (length >= MIN_MATCH) {
                symbols[symbolCount++] = (length shl 16) or distance
                at += length
                insertUpTo(at)
            } else {
                literal(at)
                at++
            }
            if (symbolCount >= BLOCK_SYMBOLS - 1) block(at, last = false)
        }
        block(size, last = true)
    }

    private fun literal(at: Int) {
        symbols[symbolCount++] = data[at].toInt() and 0xFF
    }

    private fun hash(i: Int): Int =
        (
            ((data[i].toInt() and 0xFF) shl 10) xor ((data[i + 1].toInt() and 0xFF) shl 5) xor
                (data[i + 2].toInt() and 0xFF)
        ) and
            (HASH_SIZE - 1)

    private fun longestMatch(at: Int): Int {
        if (at + 2 >= size) return 0
        val most = minOf(MAX_MATCH, size - at)
        var best = 0
        var candidate = head[hash(at)]
        var tries = MAX_CHAIN
        while (candidate >= 0 && at - candidate <= WINDOW - 1 && tries-- > 0) {
            if (candidate < at && (best == 0 || data[candidate + best] == data[at + best])) {
                var n = 0
                while (n < most && data[candidate + n] == data[at + n]) n++
                if (n > best) {
                    best = n
                    matchDistance = at - candidate
                    if (n == most) break
                }
            }
            val older = previous[candidate and (WINDOW - 1)]
            if (older >= candidate) break // Overwritten by a newer position: the chain ends here
            candidate = older
        }
        return if (best >= MIN_MATCH) best else 0
    }

    private fun block(
        end: Int,
        last: Boolean,
    ) {
        val literals = IntArray(286)
        val distances = IntArray(30)
        literals[256] = 1
        for (i in 0 until symbolCount) {
            val s = symbols[i]
            if (s < 256) {
                literals[s]++
            } else {
                literals[257 + LENGTH_CODE[s ushr 16]]++
                distances[distanceCode(s and 0xFFFF)]++
            }
        }
        val literalLengths = codeLengths(literals, 15)
        val distanceLengths = codeLengths(distances, 15)
        val literalCount = literalLengths.indexOfLast { it > 0 } + 1
        val distanceCount = distanceLengths.indexOfLast { it > 0 } + 1
        val runs = runLengths(literalLengths, literalCount, distanceLengths, distanceCount)
        val codeFrequency = IntArray(19)
        for (r in runs) codeFrequency[r and 31]++
        val codeLengthLengths = codeLengths(codeFrequency, 7)
        var orderCount = 19
        while (orderCount > 4 && codeLengthLengths[Zlib.CODE_LENGTH_ORDER[orderCount - 1]] == 0) orderCount--

        var bits = 17L + orderCount * 3
        for (r in runs) bits += codeLengthLengths[r and 31] + runExtra(r and 31)
        for (i in literals.indices) {
            bits += literals[i].toLong() * (literalLengths[i] + if (i > 256) Zlib.LENGTH_EXTRA[i - 257] else 0)
        }
        for (i in distances.indices) bits += distances[i].toLong() * (distanceLengths[i] + Zlib.DISTANCE_EXTRA[i])

        val raw = end - blockStart
        if (raw + 5L * (raw / STORED_MAX + 1) < bits / 8) {
            stored(end, last)
        } else {
            out.bits(if (last) 1 else 0, 1)
            out.bits(2, 2)
            out.bits(literalCount - 257, 5)
            out.bits(distanceCount - 1, 5)
            out.bits(orderCount - 4, 4)
            for (i in 0 until orderCount) out.bits(codeLengthLengths[Zlib.CODE_LENGTH_ORDER[i]], 3)
            val codeLengthCodes = codes(codeLengthLengths)
            for (r in runs) {
                val symbol = r and 31
                out.bits(codeLengthCodes[symbol], codeLengthLengths[symbol])
                if (symbol >= 16) out.bits(r ushr 5, runExtra(symbol))
            }
            symbols(codes(literalLengths), literalLengths, codes(distanceLengths), distanceLengths)
        }
        symbolCount = 0
        blockStart = end
    }

    private fun symbols(
        literalCodes: IntArray,
        literalLengths: IntArray,
        distanceCodes: IntArray,
        distanceLengths: IntArray,
    ) {
        for (i in 0 until symbolCount) {
            val s = symbols[i]
            if (s < 256) {
                out.bits(literalCodes[s], literalLengths[s])
                continue
            }
            val length = s ushr 16
            val distance = s and 0xFFFF
            val lengthCode = LENGTH_CODE[length]
            out.bits(literalCodes[257 + lengthCode], literalLengths[257 + lengthCode])
            out.bits(length - Zlib.LENGTH_BASE[lengthCode], Zlib.LENGTH_EXTRA[lengthCode])
            val code = distanceCode(distance)
            out.bits(distanceCodes[code], distanceLengths[code])
            out.bits(distance - Zlib.DISTANCE_BASE[code], Zlib.DISTANCE_EXTRA[code])
        }
        out.bits(literalCodes[256], literalLengths[256])
    }

    private fun stored(
        end: Int,
        last: Boolean,
    ) {
        var at = blockStart
        do {
            val n = minOf(STORED_MAX, end - at)
            out.bits(if (last && at + n == end) 1 else 0, 1)
            out.bits(0, 2)
            out.flush()
            out.bytes
                .byte(n)
                .byte(n ushr 8)
                .byte(n.inv())
                .byte(n.inv() ushr 8)
            out.bytes.bytes(data, at, at + n)
            at += n
        } while (at < end)
    }

    /** The code lengths, run-length coded: a symbol (5 bits) and its extra bits' value above. */
    private fun runLengths(
        literals: IntArray,
        literalCount: Int,
        distances: IntArray,
        distanceCount: Int,
    ): List<Int> {
        val all =
            IntArray(literalCount + distanceCount) {
                if (it <
                    literalCount
                ) {
                    literals[it]
                } else {
                    distances[it - literalCount]
                }
            }
        val runs = ArrayList<Int>()
        var i = 0
        while (i < all.size) {
            var n = 1
            while (i + n < all.size && all[i + n] == all[i]) n++
            i += n
            if (all[i - 1] == 0) {
                while (n >= 11) {
                    val take = minOf(n, 138)
                    runs += 18 or ((take - 11) shl 5)
                    n -= take
                }
                if (n >= 3) {
                    runs += 17 or ((n - 3) shl 5)
                    n = 0
                }
            } else {
                runs += all[i - 1]
                n--
                while (n >= 3) {
                    val take = minOf(n, 6)
                    runs += 16 or ((take - 3) shl 5)
                    n -= take
                }
            }
            repeat(n) { runs += all[i - 1] }
        }
        return runs
    }

    private companion object {
        const val WINDOW = 32768
        const val HASH_SIZE = 1 shl 15
        const val MIN_MATCH = 3
        const val MAX_MATCH = 258
        const val MAX_CHAIN = 64
        const val LAZY_ENOUGH = 32
        const val BLOCK_SYMBOLS = 1 shl 15
        const val STORED_MAX = 65535

        val LENGTH_CODE =
            IntArray(MAX_MATCH + 1).also { codes ->
                for (l in MIN_MATCH..MAX_MATCH) {
                    codes[l] =
                        Zlib.LENGTH_BASE.indexOfLast { it <= l }
                }
            }
        val DISTANCE_CODE =
            IntArray(512).also { codes ->
                // Exact below 257, then by 128: every later code starts on such a step
                for (d in 1..256) codes[d - 1] = Zlib.DISTANCE_BASE.indexOfLast { it <= d }
                for (i in 2 until 256) codes[256 + i] = Zlib.DISTANCE_BASE.indexOfLast { it <= (i shl 7) + 1 }
            }

        fun distanceCode(distance: Int): Int =
            if (distance <= 256) DISTANCE_CODE[distance - 1] else DISTANCE_CODE[256 + ((distance - 1) ushr 7)]

        fun runExtra(symbol: Int): Int =
            when (symbol) {
                16 -> 2
                17 -> 3
                18 -> 7
                else -> 0
            }

        /** Huffman code lengths of [frequencies], none longer than [limit]; two symbols at least. */
        fun codeLengths(
            frequencies: IntArray,
            limit: Int,
        ): IntArray {
            var used = frequencies.indices.filter { frequencies[it] > 0 }
            // A lone code would be incomplete, which some decoders refuse
            if (used.size < 2) used = (used + listOf(0, 1).filter { it !in used }).take(2)
            val sorted = used.sortedBy { frequencies[it] }
            val n = sorted.size
            // Two queues: the leaves, already sorted, and the nodes, made in increasing weight
            val weight = LongArray(2 * n - 1) { if (it < n) maxOf(1, frequencies[sorted[it]]).toLong() else 0L }
            val parent = IntArray(2 * n - 1)
            var leaf = 0
            var node = n
            for (made in n until 2 * n - 1) {
                repeat(2) {
                    val take = if (leaf < n && (node >= made || weight[leaf] <= weight[node])) leaf++ else node++
                    weight[made] += weight[take]
                    parent[take] = made
                }
            }
            val depth = IntArray(2 * n - 1)
            val counts = IntArray(maxOf(limit, n) + 1)
            for (i in 2 * n - 3 downTo 0) {
                depth[i] = depth[parent[i]] + 1
                if (i < n) counts[minOf(depth[i], limit)]++
            }
            // Codes cut to the limit oversubscribe the tree: lengthen shorter ones until it fits
            var total = 0L
            for (l in 1..limit) total += counts[l].toLong() shl (limit - l)
            while (total > 1L shl limit) {
                counts[limit]--
                for (l in limit - 1 downTo 1) {
                    if (counts[l] > 0) {
                        counts[l]--
                        counts[l + 1] += 2
                        break
                    }
                }
                total--
            }
            val lengths = IntArray(frequencies.size)
            var next = 0
            for (l in limit downTo 1) repeat(counts[l]) { lengths[sorted[next++]] = l }
            return lengths
        }

        /** The canonical codes of [lengths], bits reversed as deflate writes them. */
        fun codes(lengths: IntArray): IntArray {
            val counts = IntArray(16)
            for (l in lengths) if (l > 0) counts[l]++
            val next = IntArray(16)
            for (l in 1..15) next[l] = (next[l - 1] + if (l > 1) counts[l - 1] else 0) shl 1
            return IntArray(lengths.size) { i ->
                val l = lengths[i]
                if (l == 0) {
                    0
                } else {
                    var code = next[l]++
                    var reversed = 0
                    repeat(l) {
                        reversed = (reversed shl 1) or (code and 1)
                        code = code ushr 1
                    }
                    reversed
                }
            }
        }
    }
}

private class Inflater(
    private val data: ByteArray,
    private var at: Int,
    private val limit: Int,
) {
    private val out = Bytes(minOf(limit, maxOf(64, minOf(data.size, 1 shl 24) * 4)))
    private var held = 0
    private var count = 0

    private fun bits(n: Int): Int {
        while (count < n) {
            require(at < data.size) { "The zlib stream is truncated" }
            held = held or ((data[at++].toInt() and 0xFF) shl count)
            count += 8
        }
        val value = held and ((1 shl n) - 1)
        held = held ushr n
        count -= n
        return value
    }

    fun run(): Bytes {
        do {
            val last = bits(1)
            when (bits(2)) {
                0 -> stored()
                1 -> compressed(FIXED_LITERALS, FIXED_DISTANCES)
                2 -> dynamic()
                else -> throw IllegalArgumentException("The zlib stream has an unknown block type")
            }
        } while (last == 0)
        return out
    }

    private fun stored() {
        held = 0
        count = 0
        require(at + 4 <= data.size) { "The zlib stream is truncated" }
        val n = (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)
        val check = (data[at + 2].toInt() and 0xFF) or ((data[at + 3].toInt() and 0xFF) shl 8)
        at += 4
        require(n xor 0xFFFF == check && at + n <= data.size) { "The zlib stream has a corrupt stored block" }
        room(n)
        out.bytes(data, at, at + n)
        at += n
    }

    private fun dynamic() {
        val literalCount = bits(5) + 257
        val distanceCount = bits(5) + 1
        val orderCount = bits(4) + 4
        val lengthLengths = IntArray(19)
        for (i in 0 until orderCount) lengthLengths[Zlib.CODE_LENGTH_ORDER[i]] = bits(3)
        val lengthTable = Huffman(lengthLengths)
        val lengths = IntArray(literalCount + distanceCount)
        var i = 0
        while (i < lengths.size) {
            val symbol = decode(lengthTable)
            if (symbol < 16) {
                lengths[i++] = symbol
                continue
            }
            require(symbol != 16 || i > 0) { "The zlib stream repeats a code length before the first one" }
            val value = if (symbol == 16) lengths[i - 1] else 0
            val times =
                when (symbol) {
                    16 -> 3 + bits(2)
                    17 -> 3 + bits(3)
                    else -> 11 + bits(7)
                }
            require(i + times <= lengths.size) { "The zlib stream has too many code lengths" }
            repeat(times) { lengths[i++] = value }
        }
        compressed(Huffman(lengths.copyOf(literalCount)), Huffman(lengths.copyOfRange(literalCount, lengths.size)))
    }

    private fun compressed(
        literals: Huffman,
        distances: Huffman,
    ) {
        while (true) {
            val symbol = decode(literals)
            if (symbol < 256) {
                room(1)
                out.byte(symbol)
                continue
            }
            if (symbol == 256) return
            require(symbol <= 285) { "The zlib stream has an unknown length code" }
            val length = Zlib.LENGTH_BASE[symbol - 257] + bits(Zlib.LENGTH_EXTRA[symbol - 257])
            val code = decode(distances)
            require(code < 30) { "The zlib stream has an unknown distance code" }
            val distance = Zlib.DISTANCE_BASE[code] + bits(Zlib.DISTANCE_EXTRA[code])
            require(distance <= out.size) { "The zlib stream refers before its start" }
            room(length)
            repeat(length) { out.byte(out.data[out.size - distance].toInt()) }
        }
    }

    private fun room(extra: Int) =
        require(extra <= limit - out.size) {
            "The zlib stream gives more than the $limit bytes expected"
        }

    private fun decode(table: Huffman): Int {
        var code = 0
        var first = 0
        var index = 0
        for (length in 1..15) {
            code = code or bits(1)
            val n = table.counts[length]
            if (code - n < first) return table.symbols[index + code - first]
            index += n
            first = (first + n) shl 1
            code = code shl 1
        }
        throw IllegalArgumentException("The zlib stream has an invalid code")
    }

    private class Huffman(
        lengths: IntArray,
    ) {
        val counts = IntArray(16)
        val symbols = IntArray(lengths.size)

        init {
            for (l in lengths) if (l > 0) counts[l]++
            var left = 1
            for (l in 1..15) {
                left = left * 2 - counts[l]
                require(left >= 0) { "The zlib stream has an oversubscribed code" }
            }
            val offsets = IntArray(17)
            for (l in 1..15) offsets[l + 1] = offsets[l] + counts[l]
            lengths.forEachIndexed { symbol, l -> if (l > 0) symbols[offsets[l]++] = symbol }
        }
    }

    private companion object {
        val FIXED_LITERALS =
            Huffman(
                IntArray(288) {
                    when {
                        it < 144 -> 8
                        it < 256 -> 9
                        it < 280 -> 7
                        else -> 8
                    }
                },
            )
        val FIXED_DISTANCES = Huffman(IntArray(30) { 5 })
    }
}
