// A port of Media3's format state machine: kept close to the original.
@file:Suppress("MagicNumber", "DestructuringDeclarationWithTooManyEntries")

package dev.nucleusframework.mediaplayer.subtitle

/** Unit of a `tts:fontSize` value. */
internal enum class TtmlFontSizeUnit {
    /** Pixels of the root container (`tts:extent` on `<tt>`). */
    PIXEL,

    /** A factor of the enclosing font size. */
    EM,

    /** A percentage of the enclosing font size. */
    PERCENT,

    /** Cells of `ttp:cellResolution` (an extension over Media3). */
    CELL,

    /** A percentage of the root container height, IMSC's `rh` (an extension over Media3). */
    ROOT_HEIGHT,
}

/** A parsed `tts:fontSize`. */
internal data class TtmlFontSize(
    internal val unit: TtmlFontSizeUnit,
    internal val value: Float,
)

/** Ruby role of an element; only used to drop ruby text, which is not rendered. */
internal enum class TtmlRubyType {
    CONTAINER,
    BASE,
    TEXT,
    DELIMITER,
}

/**
 * Style properties of a TTML element or of a `<style>` definition, Media3's `TtmlStyle` without
 * text emphasis, text combine, shear and multi-row alignment. A null property is unspecified.
 */
internal class TtmlStyle {
    internal var id: String? = null
    internal var fontColor: Int? = null
    internal var backgroundColor: Int? = null
    internal var bold: Boolean? = null
    internal var italic: Boolean? = null
    internal var underline: Boolean? = null
    internal var linethrough: Boolean? = null
    internal var fontFamily: String? = null
    internal var fontSize: TtmlFontSize? = null
    internal var textAlign: SubtitleLayout.TextAlignment? = null
    internal var rubyType: TtmlRubyType? = null
    internal var origin: String? = null
    internal var extent: String? = null

    /**
     * Fills the unspecified properties from a referential [ancestor] (Media3's `chain`): unlike
     * tree inheritance, chaining also takes the background colour and the ruby role.
     */
    internal fun chain(ancestor: TtmlStyle?): TtmlStyle {
        if (ancestor == null) return this
        if (fontColor == null) fontColor = ancestor.fontColor
        if (bold == null) bold = ancestor.bold
        if (italic == null) italic = ancestor.italic
        if (fontFamily == null) fontFamily = ancestor.fontFamily
        if (linethrough == null) linethrough = ancestor.linethrough
        if (underline == null) underline = ancestor.underline
        if (textAlign == null) textAlign = ancestor.textAlign
        if (fontSize == null) fontSize = ancestor.fontSize
        if (origin == null) origin = ancestor.origin
        if (extent == null) extent = ancestor.extent
        if (backgroundColor == null) backgroundColor = ancestor.backgroundColor
        if (rubyType == null) rubyType = ancestor.rubyType
        return this
    }

    /** A copy, so that resolving a node's references never alters the parsed style. */
    internal fun copy(): TtmlStyle {
        val copy = TtmlStyle()
        copy.id = id
        return copy.chain(this)
    }
}

/**
 * A TTML region, already resolved to cue layout fractions as Media3's `TtmlParser` does.
 *
 * @property position Left edge as a fraction of the width
 * @property line Edge selected by [lineAnchor] as a fraction of the height
 * @property width Width as a fraction of the width
 * @property height Height as a fraction of the height
 * @property textSize Height of one cell (`1 / rows` of `ttp:cellResolution`)
 */
internal data class TtmlRegion(
    internal val id: String,
    internal val position: Float = SubtitleLayout.UNSET,
    internal val line: Float = SubtitleLayout.UNSET,
    internal val lineAnchor: SubtitleLayout.Anchor = SubtitleLayout.Anchor.START,
    internal val width: Float = SubtitleLayout.UNSET,
    internal val height: Float = SubtitleLayout.UNSET,
    internal val textSize: Float = SubtitleLayout.UNSET,
) {
    /** Whether this is the implicit region of content that names none. */
    internal val isAnonymous: Boolean get() = id == TTML_ANONYMOUS_REGION_ID
}

/** Id of the implicit region. */
internal const val TTML_ANONYMOUS_REGION_ID: String = ""

/** Parses TTML colour expressions into ARGB. */
internal object TtmlColors {
    private val RGB = Regex("^rgb\\((\\d+),(\\d+),(\\d+)\\)$")
    private val RGBA = Regex("^rgba\\((\\d+),(\\d+),(\\d+),(\\d+)\\)$")

    private val NAMED: Map<String, Int> =
        mapOf(
            "transparent" to 0x00000000,
            "black" to 0xFF000000.toInt(),
            "silver" to 0xFFC0C0C0.toInt(),
            "gray" to 0xFF808080.toInt(),
            "grey" to 0xFF808080.toInt(),
            "white" to 0xFFFFFFFF.toInt(),
            "maroon" to 0xFF800000.toInt(),
            "red" to 0xFFFF0000.toInt(),
            "purple" to 0xFF800080.toInt(),
            "fuchsia" to 0xFFFF00FF.toInt(),
            "magenta" to 0xFFFF00FF.toInt(),
            "green" to 0xFF008000.toInt(),
            "lime" to 0xFF00FF00.toInt(),
            "olive" to 0xFF808000.toInt(),
            "yellow" to 0xFFFFFF00.toInt(),
            "navy" to 0xFF000080.toInt(),
            "blue" to 0xFF0000FF.toInt(),
            "teal" to 0xFF008080.toInt(),
            "aqua" to 0xFF00FFFF.toInt(),
            "cyan" to 0xFF00FFFF.toInt(),
            "orange" to 0xFFFFA500.toInt(),
        )

    /**
     * Parses `#rrggbb`, `#rrggbbaa`, `rgb(r,g,b)`, `rgba(r,g,b,a)` (alpha 0–255, as TTML
     * defines it) and the TTML named colours; null when [value] is none of them.
     */
    internal fun parse(value: String): Int? {
        val expression = value.filterNot { it.isWhitespace() }
        if (expression.startsWith('#')) {
            val hex = expression.substring(1)
            if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            val parsed = hex.toLongOrNull(16) ?: return null
            return when (hex.length) {
                6 -> (0xFF000000L or parsed).toInt()
                8 -> (((parsed and 0xFF) shl 24) or (parsed ushr 8)).toInt()
                else -> null
            }
        }
        val lower = expression.lowercase()
        RGBA.matchEntire(lower)?.let { match ->
            val (r, g, b, a) = match.destructured
            return argb(a, r, g, b)
        }
        RGB.matchEntire(lower)?.let { match ->
            val (r, g, b) = match.destructured
            return argb("255", r, g, b)
        }
        return NAMED[lower]
    }

    private fun argb(
        a: String,
        r: String,
        g: String,
        b: String,
    ): Int? {
        val channels = listOf(a, r, g, b).map { it.toIntOrNull()?.coerceIn(0, 255) ?: return null }
        return (channels[0] shl 24) or (channels[1] shl 16) or (channels[2] shl 8) or channels[3]
    }
}
