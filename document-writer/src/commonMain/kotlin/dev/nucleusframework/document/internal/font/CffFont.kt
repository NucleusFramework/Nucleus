// Parsers: each check names what is wrong; Compact Font Format operators and encodings (Adobe TN 5176).
@file:Suppress("ThrowsCount", "LoopWithTooManyJumpStatements", "MagicNumber")

package dev.nucleusframework.document.internal.font

import dev.nucleusframework.document.DocumentFontException
import dev.nucleusframework.document.internal.Bytes

/**
 * The PostScript outlines of an OpenType font. [subset] rewrites them as a CID-keyed font whose
 * CIDs are its glyph numbers, whatever the source was: the one shape in which a PDF's character
 * codes name glyphs directly.
 */
internal class CffFont(
    private val data: FontData,
    private val glyphCount: Int,
) {
    private class Index(
        val items: List<FontData>,
        val end: Int,
    )

    private class Entry(
        val operator: Int,
        val operands: List<Double>,
        /** Operands and operator, as written. */
        val raw: FontData,
    )

    private class SubFont(
        val dictionary: List<Entry>,
        val privateEntries: List<Entry>,
        val subroutines: Index?,
    )

    private val top: List<Entry>
    private val globalSubroutines: Index
    private val glyphs: List<FontData>
    private val subFonts: List<SubFont>
    private val select: IntArray?

    init {
        val names = index(data.u8(2))
        val tops = index(names.end)
        val strings = index(tops.end)
        globalSubroutines = index(strings.end)
        top = dictionary(tops.items.firstOrNull() ?: throw DocumentFontException("The CFF table has no font"))
        if (number(top, CHARSTRING_TYPE, 2) != 2) throw DocumentFontException("The CFF table has Type 1 charstrings")
        glyphs = index(offset(top, CHAR_STRINGS) ?: throw DocumentFontException("The CFF table has no glyphs")).items
        if (glyphs.size <
            glyphCount
        ) {
            throw DocumentFontException("The CFF table has ${glyphs.size} glyphs out of $glyphCount")
        }
        if (top.any { it.operator == ROS }) {
            val fonts = index(offset(top, FD_ARRAY) ?: throw DocumentFontException("The CFF table has no font array"))
            subFonts = fonts.items.map { subFont(dictionary(it)) }
            select =
                readSelect(offset(top, FD_SELECT) ?: throw DocumentFontException("The CFF table has no font selector"))
        } else {
            subFonts = listOf(subFont(top))
            select = null
        }
    }

    private fun subFont(dictionary: List<Entry>): SubFont {
        val entry = dictionary.firstOrNull { it.operator == PRIVATE } ?: return SubFont(dictionary, emptyList(), null)
        if (entry.operands.size != 2) throw DocumentFontException("The CFF table has a malformed private dictionary")
        val size = entry.operands[0].toInt()
        val at = entry.operands[1].toInt()
        val entries = dictionary(data.slice(at, size))
        val subroutines = offset(entries, SUBROUTINES)?.let { index(at + it) }
        return SubFont(dictionary, entries, subroutines)
    }

    private fun readSelect(at: Int): IntArray {
        val out = IntArray(glyphs.size)
        when (data.u8(at)) {
            0 -> for (g in out.indices) out[g] = data.u8(at + 1 + g)
            3 -> {
                val ranges = data.u16(at + 1)
                for (r in 0 until ranges) {
                    val from = data.u16(at + 3 + 3 * r)
                    val to = data.u16(at + 6 + 3 * r)
                    // Overlapping ranges would cost up to 65535 × 65535 steps
                    if (to <= from) throw DocumentFontException("The CFF table has a malformed font selector")
                    for (g in from until minOf(to, out.size)) out[g] = data.u8(at + 5 + 3 * r)
                }
            }
            else -> throw DocumentFontException("The CFF table has an unknown font selector")
        }
        if (out.any { it >= subFonts.size }) throw DocumentFontException("The CFF table selects a missing font")
        return out
    }

    private fun index(at: Int): Index {
        val count = data.u16(at)
        if (count == 0) return Index(emptyList(), at + 2)
        val width = data.u8(at + 2)
        if (width !in 1..4) throw DocumentFontException("The CFF table has a malformed index")
        val base = at + 2 + (count + 1) * width

        fun offset(i: Int): Int {
            var value = 0L
            for (b in 0 until width) value = (value shl 8) or data.u8(at + 3 + i * width + b).toLong()
            if (value < 1 ||
                value > data.size
            ) {
                throw DocumentFontException("The CFF table has an index entry out of range")
            }
            return value.toInt()
        }
        val items = ArrayList<FontData>(minOf(count, data.size))
        var from = offset(0)
        for (i in 1..count) {
            val to = offset(i)
            items += data.slice(base + from, to - from)
            from = to
        }
        return Index(items, base + from)
    }

    private fun dictionary(source: FontData): List<Entry> {
        val entries = ArrayList<Entry>()
        val operands = ArrayList<Double>()
        var start = 0
        var at = 0
        while (at < source.size) {
            val b = source.u8(at++)
            when {
                b <= 21 -> {
                    val operator = if (b == 12) 0x0C00 or source.u8(at++) else b
                    entries += Entry(operator, operands.toList(), source.slice(start, at - start))
                    operands.clear()
                    start = at
                }
                b == 28 -> {
                    operands += source.i16(at).toDouble()
                    at += 2
                }
                b == 29 -> {
                    operands += source.u32(at).toInt().toDouble()
                    at += 4
                }
                b == 30 -> {
                    // A real number: nibbles up to 0xF. No operand read here is one
                    while (true) {
                        val pair = source.u8(at++)
                        if (pair and 0xF == 0xF || pair ushr 4 == 0xF) break
                    }
                    operands += Double.NaN
                }
                b in 32..246 -> operands += (b - 139).toDouble()
                b in 247..250 -> operands += ((b - 247) * 256 + source.u8(at++) + 108).toDouble()
                b in 251..254 -> operands += (-(b - 251) * 256 - source.u8(at++) - 108).toDouble()
                else -> throw DocumentFontException("The CFF table has a malformed dictionary")
            }
            if (operands.size > MAX_OPERANDS) throw DocumentFontException("The CFF table has a malformed dictionary")
        }
        return entries
    }

    private fun number(
        entries: List<Entry>,
        operator: Int,
        default: Int,
    ): Int =
        entries
            .firstOrNull { it.operator == operator }
            ?.operands
            ?.firstOrNull()
            ?.takeIf { !it.isNaN() }
            ?.toInt()
            ?: default

    private fun offset(
        entries: List<Entry>,
        operator: Int,
    ): Int? = number(entries, operator, 0).takeIf { it != 0 }

    /** Glyphs that are not [kept] draw nothing. */
    fun subset(
        chosen: IntArray,
        kept: (Int) -> Boolean = { true },
    ): ByteArray {
        val used = chosen.map { select?.get(it) ?: 0 }.distinct().sorted()
        val out = Bytes(1 shl 14)
        out
            .byte(1)
            .byte(0)
            .byte(4)
            .byte(4)
        out.index(listOf(Bytes().ascii("Subset")))
        // Offsets are written as five-byte integers, so the dictionary's size does not depend on them
        val dictionarySize = topDictionary(0, 0, 0, 0, chosen.size).size
        val strings = listOf(Bytes().ascii("Adobe"), Bytes().ascii("Identity"))
        val globals = Bytes().apply { index(globalSubroutines.items.map(::bytesOf)) }
        val start = out.size + indexSize(listOf(dictionarySize)) + indexSize(strings.map { it.size }) + globals.size

        val body = Bytes(1 shl 14)
        val charset = start + body.size
        if (chosen.size > 1) body.byte(2).u16(1).u16(chosen.size - 2) else body.byte(0)
        val fdSelect = start + body.size
        body.byte(0)
        for (g in chosen) body.byte(used.indexOf(select?.get(g) ?: 0))
        val charStrings = start + body.size
        body.index(chosen.map { if (kept(it)) bytesOf(glyphs[it]) else Bytes(1).byte(END_CHAR) })
        val fontDictionaries =
            used.map { f ->
                val sub = subFonts[f]
                val at = start + body.size
                val size = privateDictionary(sub, body)
                Bytes().apply {
                    // A name-keyed font keeps its matrix in the top dictionary, where it was
                    if (select != null) {
                        sub.dictionary
                            .firstOrNull { it.operator == FONT_MATRIX }
                            ?.raw
                            ?.copyTo(this)
                    }
                    longInt(size).longInt(at).byte(PRIVATE)
                }
            }
        val fdArray = start + body.size
        body.index(fontDictionaries)

        out.index(listOf(topDictionary(charset, fdSelect, charStrings, fdArray, chosen.size)))
        out.index(strings)
        out.bytes(globals)
        check(out.size == start) { "CFF layout: ${out.size} instead of $start" }
        return out.bytes(body).toByteArray()
    }

    private fun topDictionary(
        charset: Int,
        fdSelect: Int,
        charStrings: Int,
        fdArray: Int,
        count: Int,
    ): Bytes {
        val out = Bytes()
        // Registry and ordering, in the short forms every other producer writes
        out
            .byte(28)
            .u16(FIRST_CUSTOM_STRING)
            .byte(28)
            .u16(FIRST_CUSTOM_STRING + 1)
            .byte(139)
            .operator(ROS)
        for (e in top) if (e.operator == FONT_MATRIX || e.operator == FONT_BOUNDS) e.raw.copyTo(out)
        out.longInt(count).operator(CID_COUNT)
        out.longInt(charset).operator(CHARSET)
        out.longInt(fdSelect).operator(FD_SELECT)
        out.longInt(charStrings).operator(CHAR_STRINGS)
        out.longInt(fdArray).operator(FD_ARRAY)
        return out
    }

    /** Writes the private dictionary and its subroutines right after it; the dictionary's size. */
    private fun privateDictionary(
        font: SubFont,
        out: Bytes,
    ): Int {
        val at = out.size
        for (e in font.privateEntries) if (e.operator != SUBROUTINES) e.raw.copyTo(out)
        val subroutines = font.subroutines ?: return out.size - at
        val size = out.size - at + 6 // This entry: an integer of five bytes, an operator of one
        out.longInt(size).byte(SUBROUTINES)
        out.index(subroutines.items.map(::bytesOf))
        return size
    }

    private fun bytesOf(source: FontData): Bytes = Bytes(source.size).also { source.copyTo(it) }

    private fun Bytes.longInt(value: Int): Bytes = byte(29).u32(value)

    private fun Bytes.operator(code: Int): Bytes = if (code > 0xFF) byte(12).byte(code) else byte(code)

    private fun Bytes.index(items: List<Bytes>): Bytes {
        u16(items.size)
        if (items.isEmpty()) return this
        byte(4)
        var at = 1
        u32(at)
        for (item in items) {
            at += item.size
            u32(at)
        }
        for (item in items) bytes(item)
        return this
    }

    private fun indexSize(sizes: List<Int>): Int = 3 + 4 * (sizes.size + 1) + sizes.sum()

    private companion object {
        const val END_CHAR = 14
        const val FONT_BOUNDS = 5
        const val CHARSET = 15
        const val CHAR_STRINGS = 17
        const val PRIVATE = 18
        const val SUBROUTINES = 19
        const val CHARSTRING_TYPE = 0x0C06
        const val FONT_MATRIX = 0x0C07
        const val ROS = 0x0C1E
        const val CID_COUNT = 0x0C22
        const val FD_ARRAY = 0x0C24
        const val FD_SELECT = 0x0C25
        const val FIRST_CUSTOM_STRING = 391
        const val MAX_OPERANDS = 513
    }
}
