package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Bytes

/**
 * Fonts made here, so that every platform tests with the same ones and nothing is redistributed:
 * each character is a box whose size is its own, and `Å` is made of `A` and a small box.
 */
internal object TestFonts {
    const val UNITS = 1000

    /** `.notdef`, space, A to Z, Å, alef to tav, and a point (sheva) of no width. */
    val characters: List<Int> = listOf(0, 0x20) + ('A'..'Z').map { it.code } + 0xC5 + ('א'..'ת').map { it.code } + 0x5B0

    fun advance(glyph: Int): Int =
        when (characters[glyph]) {
            0x20 -> 250
            0x5B0 -> 0
            else -> 400 + 10 * glyph
        }

    private fun height(glyph: Int): Int = 500 + 5 * glyph

    val trueType: ByteArray by lazy { font(postScript = false) }
    val postScript: ByteArray by lazy { font(postScript = true) }

    /** [trueType] and a copy of it as a collection. */
    val collection: ByteArray by lazy {
        val head =
            Bytes()
                .ascii("ttcf")
                .u32(0x00010000)
                .u32(2)
                .u32(20)
                .u32(20)
        // Table offsets count from the start of the file: they move by the collection's header
        val font = trueType.copyOf()
        val tables = font[5].toInt()
        for (t in 0 until tables) {
            val at = 12 + 16 * t + 8
            var offset = 20
            for (i in 0 until 4) offset += (font[at + i].toInt() and 0xFF) shl (24 - 8 * i)
            for (i in 0 until 4) font[at + i] = (offset ushr (24 - 8 * i)).toByte()
        }
        head.bytes(font).toByteArray()
    }

    /** The same with the table Windows wants, which an XPS document needs. */
    val standaloneTrueType: ByteArray by lazy { font(postScript = false, isStandalone = true) }
    val standalonePostScript: ByteArray by lazy { font(postScript = true, isStandalone = true) }

    private fun font(
        postScript: Boolean,
        isStandalone: Boolean = false,
    ): ByteArray {
        val count = characters.size
        val tables = LinkedHashMap<String, Bytes>()
        if (postScript) {
            tables["CFF "] = cff()
        } else {
            val glyf = Bytes()
            val loca = Bytes()
            for (g in 0 until count) {
                loca.u32(glyf.size)
                if (g == 1) continue
                if (characters[g] == 0xC5) {
                    // Glyph 2 (A), then glyph 3 at half scale, moved up
                    glyf
                        .u16(-1)
                        .u16(0)
                        .u16(0)
                        .u16(600)
                        .u16(800)
                    glyf
                        .u16(0x0023)
                        .u16(2)
                        .u16(0)
                        .u16(0)
                    glyf
                        .u16(0x000B)
                        .u16(3)
                        .u16(100)
                        .u16(600)
                        .u16(0x2000)
                        .align4()
                    continue
                }
                val w = maxOf(100, advance(g) - 100)
                val h = height(g)
                glyf
                    .u16(1)
                    .u16(50)
                    .u16(0)
                    .u16(50 + w)
                    .u16(h)
                glyf.u16(3).u16(0)
                repeat(4) { glyf.byte(1) }
                glyf
                    .u16(50)
                    .u16(0)
                    .u16(w)
                    .u16(0)
                glyf
                    .u16(0)
                    .u16(h)
                    .u16(0)
                    .u16(-h)
                    .align4()
            }
            loca.u32(glyf.size)
            tables["glyf"] = glyf
            tables["loca"] = loca
        }
        tables["cmap"] = cmap()
        tables["head"] =
            Bytes()
                .u32(0x00010000)
                .u32(0x00010000)
                .u32(0)
                .u32(0x5F0F3CF5)
                .u16(0)
                .u16(UNITS)
                .u32(0)
                .u32(0)
                .u32(0)
                .u32(0)
                .u16(0)
                .u16(-200)
                .u16(1000)
                .u16(900)
                .u16(0)
                .u16(8)
                .u16(2)
                .u16(1)
                .u16(0)
        tables["hhea"] =
            Bytes()
                .u32(0x00010000)
                .u16(800)
                .u16(-200)
                .u16(0)
                .u16(1000)
                .apply { repeat(11) { u16(0) } }
                .u16(count)
        tables["hmtx"] = Bytes().apply { for (g in 0 until count) u16(advance(g)).u16(50) }
        tables["maxp"] =
            if (postScript) {
                Bytes().u32(0x00005000).u16(count)
            } else {
                Bytes()
                    .u32(
                        0x00010000,
                    ).u16(count)
                    .u16(4)
                    .u16(1)
                    .u16(8)
                    .u16(2)
                    .u16(2)
                    .apply { repeat(7) { u16(0) } }
                    .u16(2)
                    .u16(1)
            }
        if (isStandalone) {
            tables["OS/2"] =
                Bytes()
                    .u16(4)
                    .u16(500)
                    .u16(400)
                    .u16(5)
                    .apply { repeat(44) { u16(0) } }
        }
        tables["name"] =
            "NucleusTest".let { n ->
                Bytes().u16(0).u16(1).u16(18).u16(3).u16(1).u16(0x409).u16(6).u16(n.length * 2).u16(0).apply {
                    for (c in n) u16(c.code)
                }
            }
        tables["post"] = Bytes().u32(0x00030000).apply { repeat(7) { u32(0) } }
        return assemble(if (postScript) 0x4F54544F else 0x00010000, tables)
    }

    /** Format 4, one segment per character. */
    private fun cmap(): Bytes {
        val entries = characters.withIndex().drop(1).sortedBy { it.value }
        val n = entries.size + 1
        val out =
            Bytes()
                .u16(0)
                .u16(1)
                .u16(3)
                .u16(1)
                .u32(12)
        out
            .u16(4)
            .u16(16 + 8 * n)
            .u16(0)
            .u16(n * 2)
            .u16(0)
            .u16(0)
            .u16(0)
        for (e in entries) out.u16(e.value)
        out.u16(0xFFFF).u16(0)
        for (e in entries) out.u16(e.value)
        out.u16(0xFFFF)
        for (e in entries) out.u16(e.index - e.value)
        out.u16(1)
        repeat(n) { out.u16(0) }
        return out
    }

    private fun cff(): Bytes {
        fun number(v: Int) = Bytes().byte(28).u16(v)
        // Subroutine 0 (called with its bias, -107) closes every box with its last side
        val subroutine = Bytes().byte(5).byte(11) // rlineto, return
        val glyphs =
            characters.indices.map { g ->
                val out = number(advance(g)) // The width comes first, over a nominal one of 0
                if (g != 1) {
                    val w = maxOf(100, advance(g) - 100)
                    val h = height(g)
                    out.bytes(number(50)).bytes(number(0)).byte(21) // rmoveto
                    out
                        .bytes(
                            number(w),
                        ).bytes(number(0))
                        .bytes(number(0))
                        .bytes(number(h))
                        .bytes(number(-w))
                        .bytes(number(0))
                    out.bytes(number(-107)).byte(10) // callsubr
                }
                out.byte(14)
            }
        val names = characters.indices.drop(1).map { Bytes().ascii("g$it") }
        val head =
            Bytes()
                .byte(1)
                .byte(0)
                .byte(4)
                .byte(4)
                .bytes(index(listOf(Bytes().ascii("NucleusTest"))))

        fun top(
            charset: Int,
            charStrings: Int,
            private: Int,
        ) = Bytes()
            .byte(
                29,
            ).u32(charset)
            .byte(15)
            .byte(29)
            .u32(charStrings)
            .byte(17)
            .byte(29)
            .u32(3)
            .byte(29)
            .u32(private)
            .byte(18)
        val strings = index(names)
        val globals = index(emptyList())
        val start = head.size + index(listOf(top(0, 0, 0))).size + strings.size + globals.size
        val charset = Bytes().byte(0).apply { for (i in names.indices) u16(391 + i) }
        val charStrings = index(glyphs)
        val private = start + charset.size + charStrings.size
        return head
            .bytes(index(listOf(top(start, start + charset.size, private))))
            .bytes(strings)
            .bytes(globals)
            .bytes(charset)
            .bytes(charStrings)
            .byte(139 + 3) // Subroutines 3 bytes after the start of the private dictionary
            .byte(19)
            .byte(0)
            .bytes(index(listOf(subroutine)))
    }

    private fun index(items: List<Bytes>): Bytes {
        val out = Bytes().u16(items.size)
        if (items.isEmpty()) return out
        out.byte(2)
        var at = 1
        out.u16(at)
        for (i in items) {
            at += i.size
            out.u16(at)
        }
        for (i in items) out.bytes(i)
        return out
    }

    private fun assemble(
        version: Int,
        tables: Map<String, Bytes>,
    ): ByteArray {
        val out =
            Bytes()
                .u32(version)
                .u16(tables.size)
                .u16(0)
                .u16(0)
                .u16(0)
        var at = 12 + 16 * tables.size
        for ((tag, data) in tables.toList().sortedBy { it.first }) {
            out
                .ascii(tag)
                .u32(0)
                .u32(at)
                .u32(data.size)
            at += (data.size + 3) / 4 * 4
        }
        for ((_, data) in tables.toList().sortedBy { it.first }) out.bytes(data).align4()
        return out.toByteArray()
    }
}
