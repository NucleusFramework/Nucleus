// Parsers: each check names what is wrong; OpenType table layouts.
@file:Suppress("ThrowsCount", "LoopWithTooManyJumpStatements", "MagicNumber")

package dev.nucleusframework.document.internal.font

import dev.nucleusframework.document.DocumentFontException
import dev.nucleusframework.document.internal.Bytes

/** Bytes of a font, read with every bound checked: a font is untrusted input. */
internal class FontData(
    val bytes: ByteArray,
    val start: Int = 0,
    val end: Int = bytes.size,
) {
    val size: Int get() = end - start

    fun u8(at: Int): Int {
        if (at < 0 || at >= size) throw DocumentFontException("The font is truncated: byte $at of a table of $size")
        return bytes[start + at].toInt() and 0xFF
    }

    fun u16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)

    fun i16(at: Int): Int = u16(at).toShort().toInt()

    fun u32(at: Int): Long = (u16(at).toLong() shl 16) or u16(at + 2).toLong()

    /** A 32-bit offset or length that must fit an array. */
    fun offset(at: Int): Int {
        val value = u32(at)
        if (value > Int.MAX_VALUE) throw DocumentFontException("The font has an offset out of range: $value")
        return value.toInt()
    }

    fun slice(
        from: Int,
        length: Int,
    ): FontData {
        if (from < 0 || length < 0 || from > size - length) {
            throw DocumentFontException("The font is truncated: $length bytes at $from of $size")
        }
        return FontData(bytes, start + from, start + from + length)
    }

    fun copyTo(out: Bytes) {
        out.bytes(bytes, start, end)
    }
}

/** An OpenType font with TrueType or CFF outlines: its metrics, its characters, and [subset]. */
internal class FontFile(
    bytes: ByteArray,
    collectionIndex: Int,
) {
    private val tables = HashMap<String, FontData>()

    val unitsPerEm: Int
    val glyphCount: Int
    val ascent: Int
    val descent: Int
    val capHeight: Int
    val bounds: IntArray
    val italicAngle: Double
    val weight: Int
    val isFixedPitch: Boolean
    val postScriptName: String
    val hasPostScriptOutlines: Boolean

    /** `fsType` bit 1: the maker forbids embedding. */
    val embeddingForbidden: Boolean

    /** `fsType` bit 2: documents that embed it may be printed and read, not edited. */
    val isForPrintOnly: Boolean

    private val metricCount: Int
    private val hmtx: FontData
    private val characters: CharacterMap
    private val cff: CffFont?

    /** Glyphs [check] has found whole. */
    private val sound = HashSet<Int>()
    private val components = HashSet<Int>()

    /** Glyphs composite ones are made of, which a subset holds besides those asked for. */
    val componentCount: Int get() = components.size

    init {
        readTables(FontData(bytes), collectionIndex)
        val head = table("head")
        unitsPerEm = head.u16(18)
        if (unitsPerEm !in 16..16384) throw DocumentFontException("The font has $unitsPerEm units per em")
        bounds = IntArray(4) { head.i16(36 + 2 * it) }
        if (head.size < 54) throw DocumentFontException("The font's 'head' table is truncated")
        glyphCount = table("maxp").u16(4)
        if (glyphCount == 0) throw DocumentFontException("The font has no glyph")
        val hhea = table("hhea")
        metricCount = hhea.u16(34)
        hmtx = table("hmtx")
        if (metricCount == 0 || metricCount > glyphCount || hmtx.size < metricCount * 4) {
            throw DocumentFontException("The font has inconsistent horizontal metrics")
        }
        val os2 = tables["OS/2"]?.takeIf { it.size >= 78 }
        ascent = hhea.i16(4)
        descent = hhea.i16(6)
        capHeight = if (os2 != null && os2.u16(0) >= 2 && os2.size >= 90) os2.i16(88) else ascent
        weight = os2?.u16(4)?.takeIf { it in 1..1000 } ?: 400
        embeddingForbidden = os2 != null && os2.u16(8) and 0xF == 2
        isForPrintOnly = os2 != null && os2.u16(8) and 0xF == 4
        val post = tables["post"]?.takeIf { it.size >= 16 }
        italicAngle = (post?.u32(4)?.toInt() ?: 0) / 65536.0
        isFixedPitch = post != null && post.u32(12) != 0L
        postScriptName = readPostScriptName()
        characters = tables["cmap"]?.let(CharacterMap::read) ?: CharacterMap.EMPTY
        val glyf = tables["glyf"]
        cff = if (glyf == null) CffFont(tables["CFF "] ?: throw noOutlines(), glyphCount) else null
        hasPostScriptOutlines = cff != null
        if (glyf != null) {
            if (table("maxp").size < 32) throw DocumentFontException("The font's 'maxp' table is truncated")
            val needed = (glyphCount + 1L) * if (longOffsets) 4 else 2
            if (table("loca").size < needed) throw DocumentFontException("The font's glyph index is truncated")
        }
        check(0) // Every subset has the missing glyph
    }

    private val longOffsets: Boolean get() = table("head").i16(50) != 0

    private fun noOutlines() =
        DocumentFontException(
            if ("CFF2" in tables) {
                "The font has CFF2 outlines, which a PDF cannot embed"
            } else {
                "The font has neither TrueType nor CFF outlines"
            },
        )

    private fun table(tag: String): FontData =
        tables[tag] ?: throw DocumentFontException("The font has no '$tag' table")

    private fun readTables(
        file: FontData,
        collectionIndex: Int,
    ) {
        if (file.size < 12) throw DocumentFontException("Not a font: ${file.size} bytes")
        var at = 0
        if (file.u32(0) == TAG_TTCF) {
            val fonts = file.u32(8)
            if (collectionIndex >=
                fonts
            ) {
                throw DocumentFontException("The collection has $fonts fonts, no index $collectionIndex")
            }
            at = file.offset(12 + 4 * collectionIndex)
        } else if (collectionIndex != 0) {
            throw DocumentFontException("Not a font collection: only index 0 exists")
        }
        when (file.u32(at)) {
            0x00010000L, TAG_TRUE, TAG_OTTO -> Unit
            TAG_WOFF, TAG_WOF2 -> throw DocumentFontException("WOFF fonts must be converted to TTF or OTF first")
            else -> throw DocumentFontException("Not a TrueType or OpenType font")
        }
        repeat(file.u16(at + 4)) { i ->
            val record = at + 12 + 16 * i
            val tag = CharArray(4) { file.u8(record + it).toChar() }.concatToString()
            tables[tag] = file.slice(file.offset(record + 8), file.offset(record + 12))
        }
    }

    private fun readPostScriptName(): String {
        val name = tables["name"]?.takeIf { it.size >= 6 } ?: return FALLBACK_NAME
        val strings = name.u16(4)
        for (i in 0 until name.u16(2)) {
            val at = 6 + 12 * i
            if (at + 12 > name.size) break
            if (name.u16(at + 6) != 6) continue
            val length = name.u16(at + 8)
            val from = strings + name.u16(at + 10)
            if (from + length > name.size) continue
            val wide = name.u16(at) != 1 // Every platform but Macintosh writes UTF-16BE
            val text = StringBuilder()
            for (j in 0 until length step if (wide) 2 else 1) {
                if (wide && j + 1 >= length) break
                val c = if (wide) name.u16(from + j) else name.u8(from + j)
                // A PostScript name: printable ASCII without delimiters
                if (c in 33..126 && c.toChar() !in "[](){}<>/%#") text.append(c.toChar())
            }
            if (text.isNotEmpty()) return text.take(MAX_NAME).toString()
        }
        return FALLBACK_NAME
    }

    /** The advance width of [glyph], in font units. */
    fun advance(glyph: Int): Int = hmtx.u16(4 * minOf(glyph, metricCount - 1))

    private fun leftBearing(glyph: Int): Int {
        val at = if (glyph < metricCount) 4 * glyph + 2 else 4 * metricCount + 2 * (glyph - metricCount)
        return if (at + 2 <= hmtx.size) hmtx.i16(at) else 0
    }

    /** The glyph of [codePoint], 0 when the font has none. */
    fun glyph(codePoint: Int): Int = characters.glyph(codePoint).let { if (it < glyphCount) it else 0 }

    /**
     * A font whose glyph `n` is this font's `glyphs[n]`, repeats allowed: the font program of a
     * PDF whose character codes are glyph numbers. Glyphs composite ones are made of follow. Every
     * glyph has passed [check].
     */
    fun subset(glyphs: IntArray): ByteArray = cff?.subset(glyphs) ?: subsetTrueType(glyphs)

    /** Throws when it lacks a table that a font needs outside of a PDF. */
    fun checkStandsAlone() {
        for (tag in STANDALONE_TABLES) {
            if (tag !in
                tables
            ) {
                throw DocumentFontException("$postScriptName has no '$tag' table, which an XPS document needs")
            }
        }
    }

    /**
     * This font with the same glyph numbers, where only [glyphs] and those they are made of have an outline. Every
     * glyph has passed [check].
     */
    fun keeping(glyphs: Set<Int>): ByteArray {
        val out = HashMap<String, Bytes>()
        for (tag in STANDALONE_TABLES + HINT_TABLES + "maxp") if (tag in tables) out[tag] = copy(tag)
        out.getValue("head").setU32(8, 0)
        // Version 3: no glyph names
        out["post"] =
            Bytes(32).apply {
                tables["post"]?.takeIf { it.size >= 32 }?.slice(0, 32)?.copyTo(this) ?: repeat(8) { u32(0) }
                setU32(0, 0x00030000)
            }
        if (cff != null) {
            out["CFF "] =
                cff.subset(IntArray(glyphCount) { it }) { it == 0 || it in glyphs }.let { Bytes(it.size).bytes(it) }
            return assemble(out, TAG_OTTO.toInt())
        }
        val kept = HashSet<Int>()

        fun keep(glyph: Int) {
            if (!kept.add(glyph)) return
            val source = outline(glyph) ?: return
            if (source.i16(0) < 0) forEachComponent(source) { _, component -> keep(component) }
        }
        keep(0)
        glyphs.forEach(::keep)
        val glyf = Bytes(1 shl 14)
        val loca = Bytes(4 * glyphCount + 4)
        for (g in 0 until glyphCount) {
            loca.u32(glyf.size)
            if (g in kept) outline(g)?.copyTo(glyf)
            glyf.align4()
        }
        out["glyf"] = glyf
        out["loca"] = loca.u32(glyf.size)
        out.getValue("head").data.let {
            it[50] = 0
            it[51] = 1
        }
        return assemble(out)
    }

    private fun outline(glyph: Int): FontData? {
        val loca = table("loca")
        val from = if (longOffsets) loca.offset(4 * glyph) else loca.u16(2 * glyph) * 2
        val to = if (longOffsets) loca.offset(4 * glyph + 4) else loca.u16(2 * glyph + 2) * 2
        if (to <= from) return null
        return table("glyf").slice(from, to - from).takeIf { it.size >= 10 }
    }

    private fun subsetTrueType(glyphs: IntArray): ByteArray {
        val order = ArrayList<Int>(glyphs.size + 16)
        for (g in glyphs) order += g
        val places = HashMap<Int, Int>()
        val glyf = Bytes(1 shl 14)
        val loca = Bytes()
        var next = 0
        while (next < order.size) {
            loca.u32(glyf.size)
            outline(order[next])?.let { source ->
                val at = glyf.size
                source.copyTo(glyf)
                if (source.i16(0) < 0) {
                    forEachComponent(source) { position, component ->
                        val placed = places.getOrPut(component) { order.also { it += component }.lastIndex }
                        glyf.data[at + position] = (placed ushr 8).toByte()
                        glyf.data[at + position + 1] = placed.toByte()
                    }
                }
                glyf.align4()
            }
            next++
        }
        loca.u32(glyf.size)
        val count = order.size
        val hmtxOut = Bytes(count * 4)
        for (g in order) hmtxOut.u16(advance(g)).u16(leftBearing(g))
        val out = sortedMapOf("glyf" to glyf, "loca" to loca, "hmtx" to hmtxOut)
        out["head"] =
            copy("head").also {
                it.setU32(8, 0)
                it.data[50] = 0
                it.data[51] = 1
            }
        out["hhea"] =
            copy("hhea").also {
                it.data[34] = (count ushr 8).toByte()
                it.data[35] = count.toByte()
            }
        out["maxp"] =
            copy("maxp").also {
                it.data[4] = (count ushr 8).toByte()
                it.data[5] = count.toByte()
            }
        for (tag in HINT_TABLES) if (tag in tables) out[tag] = copy(tag)
        return assemble(out)
    }

    /**
     * Throws when [glyph]'s outline, or one it is made of, is corrupt: found when it is first
     * drawn, not when the file is almost written. After it [subset] cannot fail.
     */
    fun check(glyph: Int) = check(glyph, 0)

    private fun check(
        glyph: Int,
        level: Int,
    ) {
        if (cff != null || glyph in sound) return
        // Rasterizers recurse into composite glyphs: those that contain themselves stop here
        if (level > MAX_COMPONENT_DEPTH) throw DocumentFontException("Composite glyph $glyph is nested too deep")
        val source = outline(glyph)
        if (source != null && source.i16(0) < 0) {
            forEachComponent(source) { _, component ->
                if (component >=
                    glyphCount
                ) {
                    throw DocumentFontException("Composite glyph $glyph uses missing glyph $component")
                }
                check(component, level + 1)
                components += component
            }
        }
        sound += glyph
    }

    private inline fun forEachComponent(
        glyph: FontData,
        block: (position: Int, component: Int) -> Unit,
    ) {
        var at = 10
        do {
            val flags = glyph.u16(at)
            block(at + 2, glyph.u16(at + 2))
            at += 4 + (if (flags and 1 != 0) 4 else 2)
            at +=
                when {
                    flags and 0x08 != 0 -> 2
                    flags and 0x40 != 0 -> 4
                    flags and 0x80 != 0 -> 8
                    else -> 0
                }
        } while (flags and 0x20 != 0)
    }

    private fun copy(tag: String): Bytes = Bytes(table(tag).size + 4).also { table(tag).copyTo(it) }

    private companion object {
        const val TAG_TTCF = 0x74746366L
        const val TAG_TRUE = 0x74727565L
        const val TAG_OTTO = 0x4F54544FL
        const val TAG_WOFF = 0x774F4646L
        const val TAG_WOF2 = 0x774F4632L
        const val FALLBACK_NAME = "Font"
        const val MAX_NAME = 63
        const val MAX_COMPONENT_DEPTH = 16
        val HINT_TABLES = listOf("cvt ", "fpgm", "prep")
        val STANDALONE_TABLES = listOf("head", "hhea", "hmtx", "name", "OS/2", "cmap")

        fun sortedMapOf(vararg pairs: Pair<String, Bytes>): MutableMap<String, Bytes> = mutableMapOf(*pairs)

        fun assemble(
            tables: Map<String, Bytes>,
            version: Int = 0x00010000,
        ): ByteArray {
            val tags = tables.keys.sorted()
            var power = 1
            var log = 0
            while (power * 2 <= tags.size) {
                power *= 2
                log++
            }
            val out = Bytes(tables.values.sumOf { it.size } + 512)
            out
                .u32(version)
                .u16(tags.size)
                .u16(power * 16)
                .u16(log)
                .u16((tags.size - power) * 16)
            var at = 12 + 16 * tags.size
            for (tag in tags) {
                val data = tables.getValue(tag)
                out
                    .ascii(tag)
                    .u32(checksum(data.data, 0, data.size))
                    .u32(at)
                    .u32(data.size)
                at += (data.size + 3) / 4 * 4
            }
            var headAt = 0
            for (tag in tags) {
                if (tag == "head") headAt = out.size
                out.bytes(tables.getValue(tag)).align4()
            }
            out.setU32(headAt + 8, (0xB1B0AFBAL - (checksum(out.data, 0, out.size).toLong() and 0xFFFFFFFFL)).toInt())
            return out.toByteArray()
        }

        fun checksum(
            data: ByteArray,
            from: Int,
            to: Int,
        ): Int {
            var sum = 0
            for (i in from until to) sum += (data[i].toInt() and 0xFF) shl (24 - 8 * ((i - from) and 3))
            return sum
        }
    }
}

/** The `cmap` of a font: formats 4, 6, 12 and 13, and 0 for old fonts. */
internal class CharacterMap private constructor(
    private val table: FontData?,
    private val format: Int,
    private val symbol: Boolean,
) {
    fun glyph(codePoint: Int): Int {
        if (table == null || codePoint < 0) return 0
        val glyph = lookUp(table, codePoint)
        // Symbol fonts file their characters in the private area
        return if (glyph == 0 && symbol && codePoint < 0x100) lookUp(table, 0xF000 + codePoint) else glyph
    }

    private fun lookUp(
        t: FontData,
        c: Int,
    ): Int =
        when (format) {
            0 -> if (c < 256 && 6 + c < t.size) t.u8(6 + c) else 0
            4 -> if (c <= 0xFFFF) segment(t, c) else 0
            6 -> {
                val i = c - t.u16(6)
                if (i in 0 until t.u16(8) && 10 + 2 * i + 2 <= t.size) t.u16(10 + 2 * i) else 0
            }
            else -> group(t, c)
        }

    private fun segment(
        t: FontData,
        c: Int,
    ): Int {
        val count = t.u16(6) / 2
        if (16L + 8L * count > t.size) return 0
        var low = 0
        var high = count
        while (low < high) {
            val middle = (low + high) / 2
            if (t.u16(14 + 2 * middle) < c) low = middle + 1 else high = middle
        }
        if (low == count) return 0
        val from = t.u16(16 + 2 * count + 2 * low)
        if (c < from) return 0
        val delta = t.u16(16 + 4 * count + 2 * low)
        val rangeAt = 16 + 6 * count + 2 * low
        val range = t.u16(rangeAt)
        if (range == 0) return (c + delta) and 0xFFFF
        val at = rangeAt + range + 2 * (c - from)
        if (at + 2 > t.size) return 0
        val glyph = t.u16(at)
        return if (glyph == 0) 0 else (glyph + delta) and 0xFFFF
    }

    private fun group(
        t: FontData,
        c: Int,
    ): Int {
        var low = 0
        var high = minOf(t.u32(12), (t.size - 16L) / 12).toInt()
        while (low < high) {
            val middle = (low + high) / 2
            val at = 16 + 12 * middle
            when {
                c < t.u32(at) -> high = middle
                c > t.u32(at + 4) -> low = middle + 1
                else -> {
                    val glyph = t.u32(at + 8) + if (format == 12) c - t.u32(at) else 0L
                    return if (glyph <= 0xFFFF) glyph.toInt() else 0
                }
            }
        }
        return 0
    }

    companion object {
        val EMPTY = CharacterMap(null, 0, false)

        fun read(cmap: FontData): CharacterMap {
            var best = EMPTY
            var bestRank = 0
            if (cmap.size < 4) return EMPTY
            for (i in 0 until cmap.u16(2)) {
                val at = 4 + 8 * i
                if (at + 8 > cmap.size) break
                val platform = cmap.u16(at)
                val encoding = cmap.u16(at + 2)
                val offset = cmap.u32(at + 4)
                if (offset + 16 > cmap.size) continue
                val table = cmap.slice(offset.toInt(), cmap.size - offset.toInt())
                val format = table.u16(0)
                val rank = rank(platform, encoding, format)
                if (rank > bestRank) {
                    best = CharacterMap(table, format, platform == 3 && encoding == 0)
                    bestRank = rank
                }
            }
            return best
        }

        private fun rank(
            platform: Int,
            encoding: Int,
            format: Int,
        ): Int =
            when {
                format !in listOf(0, 4, 6, 12, 13) -> 0
                platform == 3 && encoding == 10 -> 6
                platform == 0 && encoding >= 4 && format >= 12 -> 5
                platform == 3 && encoding == 1 -> 4
                platform == 0 && encoding != 5 -> 3
                platform == 3 && encoding == 0 -> 2
                platform == 1 && encoding == 0 -> 1
                else -> 0
            }
    }
}
