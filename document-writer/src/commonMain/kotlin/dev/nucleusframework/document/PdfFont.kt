@file:Suppress("MagicNumber") // Hexadecimal digits, PDF mode numbers

package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Bytes
import dev.nucleusframework.document.internal.PdfFile
import dev.nucleusframework.document.internal.font.FontFile

/** A font of a PDF, whose character codes are numbers it gives to the glyphs in use. */
internal class PdfFont(
    owner: PdfWriter,
    val id: Int,
    file: FontFile,
) : DocumentFont(owner, file) {
    /** Glyph and text of each character code. A glyph read as two texts gets two codes. */
    private class Coded(
        val glyph: Int,
        val text: String,
    ) {
        override fun equals(other: Any?): Boolean = other is Coded && other.glyph == glyph && other.text == text

        override fun hashCode(): Int = glyph * PRIME + text.hashCode()
    }

    private val codes = ArrayList<Coded>().apply { add(Coded(0, "")) }
    private val numbers = HashMap<Coded, Int>()

    internal val isUsed: Boolean get() = codes.size > 1

    /** The code that draws [glyph] and reads as [text]. */
    internal fun code(
        glyph: Int,
        text: String,
    ): Int =
        numbers.getOrPut(Coded(glyph, text)) {
            check(codes.size + file.componentCount < MAX_CODES) {
                "One font can draw $MAX_CODES different glyphs in a document: embed it again"
            }
            codes += Coded(glyph, text)
            codes.lastIndex
        }

    /** The width the file gives [code], in thousandths of the size. */
    internal fun codeWidth(code: Int): Double = file.advance(codes[code].glyph) * THOUSAND / file.unitsPerEm

    internal fun write(out: PdfFile) {
        val program = out.newId()
        val glyphs = IntArray(codes.size) { codes[it].glyph }
        val subset = file.subset(glyphs)
        if (file.hasPostScriptOutlines) {
            out.stream(program, subset) { ascii("/Subtype/CIDFontType0C") }
        } else {
            out.stream(program, subset) { ascii("/Length1 ").int(subset.size) }
        }
        val name = subsetTag(glyphs) + "+" + file.postScriptName
        val descriptor =
            out.put {
                ascii("<</Type/FontDescriptor/FontName").name(name)
                ascii("/Flags ").int(flags())
                ascii("/FontBBox[")
                for (b in file.bounds) number(scaled(b)).space()
                ascii("]/ItalicAngle ").number(file.italicAngle.coerceIn(-90.0, 90.0))
                ascii("/Ascent ").number(scaled(file.ascent)).ascii("/Descent ").number(scaled(file.descent))
                ascii("/CapHeight ").number(scaled(file.capHeight)).ascii("/StemV ").int(stem())
                ascii(if (file.hasPostScriptOutlines) "/FontFile3 " else "/FontFile2 ").ref(program).ascii(">>")
            }
        val descendant =
            out.put {
                ascii("<</Type/Font/Subtype/").ascii(if (file.hasPostScriptOutlines) "CIDFontType0" else "CIDFontType2")
                ascii("/BaseFont").name(name)
                ascii(
                    "/CIDSystemInfo<</Registry(Adobe)/Ordering(Identity)/Supplement 0>>/FontDescriptor ",
                ).ref(descriptor)
                if (!file.hasPostScriptOutlines) ascii("/CIDToGIDMap/Identity")
                ascii("/DW 0/W[0[")
                for (code in codes.indices) number(codeWidth(code)).space()
                ascii("]]>>")
            }
        val unicode = out.newId()
        val map = toUnicode()
        out.stream(unicode, map.data, map.size)
        out.put(id) {
            ascii(
                "<</Type/Font/Subtype/Type0/BaseFont",
            ).name(if (file.hasPostScriptOutlines) "$name-Identity-H" else name)
            ascii(
                "/Encoding/Identity-H/DescendantFonts[",
            ).ref(descendant).ascii("]/ToUnicode ").ref(unicode).ascii(">>")
        }
    }

    private fun scaled(units: Int): Double = units * THOUSAND / file.unitsPerEm

    private fun flags(): Int {
        var flags = SYMBOLIC
        if (file.isFixedPitch) flags = flags or FIXED_PITCH
        if (file.italicAngle != 0.0) flags = flags or ITALIC
        return flags
    }

    /** The format requires a stem width that fonts do not store: estimated from the weight. */
    @Suppress("MagicNumber")
    private fun stem(): Int = 50 + file.weight * file.weight / 4225

    /** Six letters telling this subset from others of the same font, the same for the same subset. */
    private fun subsetTag(glyphs: IntArray): String {
        var hash = id
        for (g in glyphs) hash = hash * PRIME + g
        var rest = hash.toLong() and 0xFFFFFFFFL
        return CharArray(TAG_LENGTH) {
            val letter = 'A' + (rest % LETTERS).toInt()
            rest /= LETTERS
            letter
        }.concatToString()
    }

    private fun toUnicode(): Bytes {
        val out = Bytes()
        out.ascii("/CIDInit/ProcSet findresource begin\n12 dict begin\nbegincmap\n")
        out.ascii("/CIDSystemInfo<</Registry(Adobe)/Ordering(UCS)/Supplement 0>>def\n")
        out.ascii("/CMapName/Adobe-Identity-UCS def\n/CMapType 2 def\n")
        out.ascii("1 begincodespacerange\n<0000><FFFF>\nendcodespacerange\n")
        for (block in codes.indices.filter { codes[it].text.isNotEmpty() }.chunked(CMAP_BLOCK)) {
            out.int(block.size).ascii(" beginbfchar\n")
            for (code in block) {
                out.byte('<'.code).hex16(code).ascii("><")
                for (c in codes[code].text) out.hex16(c.code)
                out.ascii(">\n")
            }
            out.ascii("endbfchar\n")
        }
        return out.ascii("endcmap\nCMapName currentdict/CMap defineresource pop\nend\nend\n")
    }

    private companion object {
        private const val PRIME = 31
        private const val THOUSAND = 1000.0
        private const val MAX_CODES = 65_535
        private const val FIXED_PITCH = 1
        private const val SYMBOLIC = 4
        private const val ITALIC = 64
        private const val TAG_LENGTH = 6
        private const val LETTERS = 26L

        /** The most entries a CMap block may have. */
        private const val CMAP_BLOCK = 100
    }
}

/** How a text's glyphs are painted. */
public enum class PdfTextMode(
    internal val code: Int,
) {
    /** Filled. */
    FILL(0),

    /** Outlined. */
    STROKE(1),

    /** Not painted, yet found and copied: the text of a scanned page. */
    INVISIBLE(3),
}
