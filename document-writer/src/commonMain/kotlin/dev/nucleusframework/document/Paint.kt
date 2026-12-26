package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Bytes

/**
 * What a shape or a text is painted with: a color, a gradient or, in a PDF, a [PdfWriter.tile]. Opacity is
 * [PageCanvas.opacity]'s.
 */
public sealed class PagePaint {
    internal class Color(
        /** The operands, then the operator of each use. */
        val components: List<Float>,
    ) : PagePaint() {
        init {
            for (c in components) fraction(c, "A color component")
        }

        fun operator(stroke: Boolean): String {
            val name =
                when (components.size) {
                    1 -> "g"
                    RGB -> "rg"
                    else -> "k"
                }
            return if (stroke) name.uppercase() else name
        }

        fun operands(out: Bytes) {
            for (c in components) out.number(c).space()
        }

        override fun equals(other: Any?): Boolean = other is Color && other.components == components

        override fun hashCode(): Int = components.hashCode()

        override fun toString(): String = "PagePaint$components"
    }

    internal class Gradient(
        val radial: Boolean,
        val coordinates: List<Float>,
        stops: List<PageGradientStop>,
        val extend: Boolean,
    ) : PagePaint() {
        /** Grays among RGB colors are made RGB: a gradient has one color space. */
        val stops: List<PageGradientStop> =
            if (stops.any { it.color.components.size == RGB }) {
                stops.map { stop ->
                    val gray = stop.color.components.singleOrNull()
                    if (gray == null) stop else PageGradientStop(stop.offset, Color(List(RGB) { gray }))
                }
            } else {
                stops.toList()
            }

        init {
            for (c in coordinates) coordinate(c, "A gradient coordinate")
            require(stops.size >= 2) { "A gradient needs two stops, has ${stops.size}" }
            require(stops.zipWithNext().all { (a, b) -> a.offset <= b.offset }) { "Gradient stops must be in order" }
            val spaces = this.stops.map { it.color.components.size }.distinct()
            require(spaces.size == 1) { "A gradient's colors cannot mix CMYK with gray or RGB" }
        }
    }

    /** A drawing repeated in both directions, made by [PdfWriter.tile]. */
    internal class Tile(
        val owner: PdfWriter,
        val usesTransparency: Boolean,
        val width: Float,
        val height: Float,
        val content: Bytes,
        val resources: Resources,
    ) : PagePaint()

    /** The colors and gradients. */
    @Suppress("MagicNumber")
    public companion object {
        internal const val RGB = 3
        private const val CHANNEL = 255f

        /** Black, in the gray space: it prints with black ink alone. */
        public val Black: PagePaint = Color(listOf(0f))

        /** White. */
        public val White: PagePaint = Color(listOf(1f))

        /** A gray, 0 (black) to 1 (white). */
        public fun gray(level: Float): PagePaint = Color(listOf(level))

        /** An sRGB color, channels 0 to 255. */
        public fun rgb(
            red: Int,
            green: Int,
            blue: Int,
        ): PagePaint {
            for (c in listOf(red, green, blue)) require(c in 0..255) { "A color channel must be 0..255, was $c" }
            return Color(listOf(red / CHANNEL, green / CHANNEL, blue / CHANNEL))
        }

        /** An sRGB color from its `0xRRGGBB` value; higher bits are ignored. */
        public fun rgb(value: Int): PagePaint = rgb((value shr 16) and 0xFF, (value shr 8) and 0xFF, value and 0xFF)

        /**
         * Ink amounts, 0 to 1. Not allowed in PDF/A here, whose output is declared sRGB; an XPS document has them as
         * RGB.
         */
        public fun cmyk(
            cyan: Float,
            magenta: Float,
            yellow: Float,
            black: Float,
        ): PagePaint = Color(listOf(cyan, magenta, yellow, black))

        /** Goes through [stops] from one point to another; past them the end colors go on when [extend]. */
        public fun linearGradient(
            fromX: Float,
            fromY: Float,
            toX: Float,
            toY: Float,
            stops: List<PageGradientStop>,
            extend: Boolean = true,
        ): PagePaint = Gradient(false, listOf(fromX, fromY, toX, toY), stops, extend)

        /** Goes through [stops] from the center to [radius]. */
        public fun radialGradient(
            centerX: Float,
            centerY: Float,
            radius: Float,
            stops: List<PageGradientStop>,
            extend: Boolean = true,
        ): PagePaint =
            Gradient(true, listOf(centerX, centerY, 0f, centerX, centerY, positive(radius, "radius")), stops, extend)
    }
}

/** A color of a gradient, at [offset] (0 to 1) of its way. */
public class PageGradientStop(
    /** Where, 0 to 1. */
    public val offset: Float,
    paint: PagePaint,
) {
    internal val color: PagePaint.Color =
        paint as? PagePaint.Color ?: throw IllegalArgumentException("A gradient stop must be a plain color")

    init {
        fraction(offset, "offset")
    }
}

/** How a line ends. */
public enum class PageLineCap {
    /** At its end point. */
    BUTT,

    /** With a half circle. */
    ROUND,

    /** Half its width further. */
    SQUARE,
}

/** How two segments meet. */
public enum class PageLineJoin {
    /** With a point. */
    MITER,

    /** With an arc. */
    ROUND,

    /** Cut flat. */
    BEVEL,
}

/** How a path is stroked. */
public class PageStroke(
    /** In points. */
    public val width: Float = 1f,
    /** How lines end. */
    public val cap: PageLineCap = PageLineCap.BUTT,
    /** How segments meet. */
    public val join: PageLineJoin = PageLineJoin.MITER,
    /** Past this ratio of the width, a [PageLineJoin.MITER] is cut flat. */
    public val miterLimit: Float = 10f,
    dash: List<Float> = emptyList(),
    /** Where in [dash] a line starts. */
    public val dashPhase: Float = 0f,
) {
    /** Lengths drawn and skipped in turn; empty for a solid line. */
    public val dash: List<Float> = dash.toList()

    init {
        positive(width, "width")
        require(miterLimit.isFinite() && miterLimit >= 1f) { "miterLimit must be at least 1, was $miterLimit" }
        coordinate(dashPhase, "dashPhase")
        require(dashPhase >= 0f) { "dashPhase must not be negative, was $dashPhase" }
        for (d in this.dash) require(coordinate(d, "A dash") >= 0f) { "A dash must not be negative, was $d" }
        // Rounded to what the file keeps: dashes that all come to nothing make readers loop
        require(
            this.dash.isEmpty() || this.dash.any { it >= MIN_DASH },
        ) { "One dash at least must be longer than nothing" }
    }

    private companion object {
        const val MIN_DASH = 0.001f
    }
}

/** How what is drawn mixes with what is under it. */
public enum class PdfBlendMode(
    internal val pdfName: String,
) {
    /** Covers it. */
    NORMAL("Normal"),

    /** Darkens, as inks do. */
    MULTIPLY("Multiply"),

    /** Lightens, as lights do. */
    SCREEN("Screen"),

    /** Multiplies the darks, screens the lights. */
    OVERLAY("Overlay"),

    /** Keeps the darker. */
    DARKEN("Darken"),

    /** Keeps the lighter. */
    LIGHTEN("Lighten"),

    /** Brightens what is under. */
    COLOR_DODGE("ColorDodge"),

    /** Darkens what is under. */
    COLOR_BURN("ColorBurn"),

    /** Multiplies or screens, after the source. */
    HARD_LIGHT("HardLight"),

    /** A softer [HARD_LIGHT]. */
    SOFT_LIGHT("SoftLight"),

    /** The difference of the two. */
    DIFFERENCE("Difference"),

    /** A softer [DIFFERENCE]. */
    EXCLUSION("Exclusion"),
}
