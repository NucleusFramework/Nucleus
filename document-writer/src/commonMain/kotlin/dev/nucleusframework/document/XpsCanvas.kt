@file:Suppress("MagicNumber") // Hexadecimal colors, hundredths of an em

package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Bytes

/**
 * Draws as the markup of an XPS page. Shapes are written where they end up, already transformed; the pen of a stroke
 * and glyphs are not points, so these keep their transformation.
 */
internal class XpsCanvas(
    private val writer: XpsWriter,
    width: Float,
    height: Float,
    /** To the markup's coordinates, which go down. */
    toMarkup: PageMatrix,
) : PageCanvas(width, height) {
    override val owner: Any get() = writer

    val out = Bytes(1 shl 12)

    /** The fonts and images it shows. */
    val resources = LinkedHashSet<String>()

    private class State(
        var matrix: PageMatrix,
        var fillOpacity: Float,
        var strokeOpacity: Float,
    ) {
        /** Elements that clip, to close with this state. */
        var clips = 0
    }

    private var state = State(toMarkup, 1f, 1f)
    private val saved = ArrayList<State>()
    private var open = true

    override fun checkOpen(): Unit = check(open) { "This canvas is only usable inside its block" }

    fun run(block: PageCanvas.() -> Unit) {
        try {
            block()
        } finally {
            open = false
        }
        closeClips()
    }

    override fun save() {
        checkOpen()
        saved += state
        state = State(state.matrix, state.fillOpacity, state.strokeOpacity)
    }

    override fun restore() {
        closeClips()
        state = saved.removeAt(saved.lastIndex)
    }

    private fun closeClips() = repeat(state.clips) { out.ascii("</Canvas>") }

    override fun transform(matrix: PageMatrix) {
        checkOpen()
        require(matrix.isInvertible) { "The transformation flattens what it is applied to" }
        state.matrix = matrix.then(state.matrix)
    }

    override fun clip(
        path: PagePath,
        evenOdd: Boolean,
    ) {
        checkOpen()
        out.ascii("<Canvas Clip=\"").data(path, state.matrix, evenOdd).ascii("\">")
        state.clips++
    }

    override fun opacity(
        fill: Float,
        stroke: Float,
    ) {
        checkOpen()
        fraction(fill, "fill")
        fraction(stroke, "stroke")
        state.fillOpacity = fill
        state.strokeOpacity = stroke
    }

    // ------------------------------------------------------------ shapes

    override fun fill(
        path: PagePath,
        paint: PagePaint,
        evenOdd: Boolean,
    ) {
        checkOpen()
        if (path.isEmpty) return
        checkPaint(paint)
        out.ascii("<Path Data=\"").data(path, state.matrix, evenOdd).ascii("\"")
        opacity(state.fillOpacity)
        painted("Path", "Fill", paint, state.matrix)
    }

    override fun stroke(
        path: PagePath,
        paint: PagePaint,
        stroke: PageStroke,
    ) {
        checkOpen()
        if (path.isEmpty) return
        checkPaint(paint)
        out.ascii("<Path Data=\"").data(path, PageMatrix.Identity, false).ascii("\"")
        matrix("RenderTransform", state.matrix)
        opacity(state.strokeOpacity)
        pen(stroke)
        painted("Path", "Stroke", paint, PageMatrix.Identity)
    }

    private fun pen(stroke: PageStroke) {
        val cap =
            when (stroke.cap) {
                PageLineCap.BUTT -> "Flat"
                PageLineCap.ROUND -> "Round"
                PageLineCap.SQUARE -> "Square"
            }
        out.ascii(" StrokeThickness=\"").precise(stroke.width).ascii("\"")
        if (stroke.cap != PageLineCap.BUTT) out.ascii(" StrokeStartLineCap=\"$cap\" StrokeEndLineCap=\"$cap\"")
        when (stroke.join) {
            PageLineJoin.MITER -> out.ascii(" StrokeMiterLimit=\"").number(stroke.miterLimit).ascii("\"")
            PageLineJoin.ROUND -> out.ascii(" StrokeLineJoin=\"Round\"")
            PageLineJoin.BEVEL -> out.ascii(" StrokeLineJoin=\"Bevel\"")
        }
        if (stroke.dash.isEmpty()) return
        // Counted in widths, and in pairs: an odd list is one that goes on with the roles exchanged
        val dash = if (stroke.dash.size % 2 == 0) stroke.dash else stroke.dash + stroke.dash
        out.ascii(" StrokeDashCap=\"$cap\" StrokeDashOffset=\"").precise(stroke.dashPhase / stroke.width)
        out.ascii("\" StrokeDashArray=\"")
        dash.forEachIndexed { i, length ->
            if (i > 0) out.space()
            out.precise(length / stroke.width)
        }
        out.ascii("\"")
    }

    override fun image(
        image: DocumentImage,
        rectangle: PageRectangle,
    ) {
        checkOpen()
        require(image is XpsImage && image.owner === writer) { "The image belongs to another document" }
        if (rectangle.width == 0f || rectangle.height == 0f) return
        resources += image.uri
        // From a square of 1 by 1 that goes down, as images do
        val place = with(rectangle) { PageMatrix(width, 0f, 0f, -height, left, top) }.then(state.matrix)
        out.ascii("<Path Data=\"").data(PagePath.rectangle(rectangle), state.matrix, false).ascii("\"")
        opacity(state.fillOpacity)
        out.ascii("><Path.Fill><ImageBrush ImageSource=\"${image.uri}\" TileMode=\"None\" ViewportUnits=\"Absolute\"")
        out.ascii(" Viewport=\"0,0,1,1\" ViewboxUnits=\"Absolute\" Viewbox=\"0,0,${image.width},${image.height}\"")
        matrix("Transform", place)
        out.ascii("/></Path.Fill></Path>")
    }

    override fun drawing(
        drawing: DocumentDrawing,
        x: Float,
        y: Float,
        scale: Float,
    ) {
        checkOpen()
        require(drawing is XpsDrawing && drawing.owner === writer) { "The drawing belongs to another document" }
        val placed = PageMatrix(scale, 0f, 0f, scale, x, y)
        require(placed.isInvertible) { "A drawing cannot be shown at the scale $scale" }
        val place = upsideDown(drawing.height).then(placed).then(state.matrix)
        val box = PagePath.rectangle(PageRectangle(0f, 0f, drawing.width, drawing.height))
        resources += drawing.resources
        out.ascii("<Canvas Clip=\"").data(box, PageMatrix.Identity, false).ascii("\"")
        matrix("RenderTransform", place)
        opacity(state.fillOpacity)
        out.ascii(">").bytes(drawing.markup).ascii("</Canvas>")
    }

    // ------------------------------------------------------------ text

    override fun glyphs(
        font: DocumentFont,
        size: Float,
        x: Float,
        y: Float,
        text: String,
        glyphs: List<PageGlyph>,
        paint: PagePaint,
    ) {
        checkOpen()
        checkText(font, size, x, y)
        checkPaint(paint)
        for (g in glyphs) checkGlyph(font, g, x, y, text)
        if (glyphs.isEmpty()) return
        font as XpsFont
        for (g in glyphs) font.use(g.id)
        resources += font.uri
        // Letters stand on coordinates that go down
        val place = PageMatrix(1f, 0f, 0f, -1f, 0f, 0f).then(state.matrix)
        val isStraight = place.a == 1f && place.b == 0f && place.c == 0f && place.d == 1f
        out.ascii("<Glyphs FontUri=\"${font.uri}\" FontRenderingEmSize=\"").precise(size)
        out.ascii("\" OriginX=\"").precise(if (isStraight) x + place.e else x)
        out.ascii("\" OriginY=\"").precise(if (isStraight) place.f - y else -y).ascii("\"")
        if (!isStraight) matrix("RenderTransform", place)
        opacity(state.fillOpacity)
        out.ascii(" Indices=\"")
        indices(glyphs, size)
        out.ascii("\"")
        painted("Glyphs", "Fill", paint, if (isStraight) state.matrix else PageMatrix(1f, 0f, 0f, -1f, 0f, 0f))
    }

    /** Each glyph with how far the next one is, and what it is off the pen, in hundredths of the size. */
    private fun indices(
        glyphs: List<PageGlyph>,
        size: Float,
    ) {
        fun hundredths(value: Double) = Bytes.toUnits(value * 100 / size)

        fun Bytes.units(units: Long) = number(units.toDouble() / Bytes.NUMBER_SCALE)

        var pen = 0L
        glyphs.forEachIndexed { i, glyph ->
            if (i > 0) out.ascii(";")
            out.int(glyph.id)
            val right = hundredths(glyph.x.toDouble()) - pen
            val up = hundredths(glyph.y.toDouble())
            out.ascii(",")
            if (i < glyphs.lastIndex) {
                // The pen cannot go back: a glyph before it is brought there by its offset
                val advance = maxOf(0L, hundredths(glyphs[i + 1].x.toDouble()) - pen)
                out.units(advance)
                pen += advance
            }
            if (right != 0L || up != 0L) out.ascii(",").units(right)
            if (up != 0L) out.ascii(",").units(up)
        }
    }

    // ------------------------------------------------------------ attributes

    private fun checkPaint(paint: PagePaint) =
        require(paint !is PagePaint.Tile) { "The tile belongs to another document" }

    private fun opacity(value: Float) {
        if (value != 1f) out.ascii(" Opacity=\"").number(value).ascii("\"")
    }

    private fun matrix(
        attribute: String,
        matrix: PageMatrix,
    ) {
        out.ascii(" $attribute=\"")
        with(matrix) {
            out.precise(a)
            for (v in listOf(b, c, d, e, f)) out.ascii(",").precise(v)
        }
        out.ascii("\"")
    }

    /** Ends [element], opened with its other attributes, giving [property] what [paint] tells. */
    private fun painted(
        element: String,
        property: String,
        paint: PagePaint,
        /** From the paint's coordinates to the element's. */
        matrix: PageMatrix,
    ) {
        when (paint) {
            is PagePaint.Color -> out.ascii(" $property=\"#").color(paint).ascii("\"/>")
            is PagePaint.Gradient -> {
                out.ascii("><$element.$property>")
                gradient(paint, matrix)
                out.ascii("</$element.$property></$element>")
            }
            is PagePaint.Tile -> error("Checked before")
        }
    }

    private fun gradient(
        gradient: PagePaint.Gradient,
        matrix: PageMatrix,
    ) {
        val name = if (gradient.radial) "RadialGradientBrush" else "LinearGradientBrush"
        val at = gradient.coordinates
        out.ascii("<$name MappingMode=\"Absolute\"")
        matrix("Transform", matrix)
        if (gradient.radial) {
            point("Center", at[0], at[1])
            point("GradientOrigin", at[0], at[1])
            out
                .ascii(" RadiusX=\"")
                .precise(at[5])
                .ascii("\" RadiusY=\"")
                .precise(at[5])
                .ascii("\"")
        } else {
            point("StartPoint", at[0], at[1])
            point("EndPoint", at[2], at[3])
        }
        out.ascii("><$name.GradientStops>")
        val first = gradient.stops.first()
        val last = gradient.stops.last()
        if (gradient.extend) {
            if (first.offset > 0f) stop(0f, first.color)
            for (s in gradient.stops) stop(s.offset, s.color)
            if (last.offset < 1f) stop(1f, last.color)
        } else {
            // The end colors always go on: clear ones, a hair further since readers may sort stops of one place
            stop(0f, first.color, "00")
            stop(HAIR, first.color)
            for (s in gradient.stops) stop(s.offset.coerceIn(HAIR, 1 - HAIR), s.color)
            stop(1 - HAIR, last.color)
            stop(1f, last.color, "00")
        }
        out.ascii("</$name.GradientStops></$name>")
    }

    private fun point(
        attribute: String,
        x: Float,
        y: Float,
    ) {
        out
            .ascii(" $attribute=\"")
            .precise(x)
            .ascii(",")
            .precise(y)
            .ascii("\"")
    }

    private fun stop(
        offset: Float,
        color: PagePaint.Color,
        alpha: String = "",
    ) {
        out
            .ascii("<GradientStop Color=\"#$alpha")
            .color(color)
            .ascii("\" Offset=\"")
            .number(offset)
            .ascii("\"/>")
    }

    /** The six digits of [color]: a gray three times, inks as light left by them. */
    private fun Bytes.color(color: PagePaint.Color): Bytes {
        val c = color.components
        val rgb =
            when (c.size) {
                1 -> List(PagePaint.RGB) { c[0] }
                PagePaint.RGB -> c
                else -> List(PagePaint.RGB) { (1 - c[it]) * (1 - c[PagePaint.RGB]) }
            }
        for (v in rgb) hex((v * 255 + 0.5f).toInt())
        return this
    }

    /** [path] in the abbreviated geometry syntax, transformed by [matrix]. */
    private fun Bytes.data(
        path: PagePath,
        matrix: PageMatrix,
        evenOdd: Boolean,
    ): Bytes {
        val at = path.coordinates

        fun point(
            x: Float,
            y: Float,
        ) = precise(matrix.mapX(x, y)).ascii(",").precise(matrix.mapY(x, y))

        ascii(if (evenOdd) "F0" else "F1")
        var next = 0
        for (verb in path.verbs) {
            when (verb) {
                PagePath.MOVE, PagePath.LINE -> {
                    ascii(if (verb == PagePath.MOVE) " M " else " L ")
                    point(at[next], at[next + 1])
                    next += 2
                }
                PagePath.CURVE -> {
                    ascii(" C")
                    repeat(3) {
                        space()
                        point(at[next], at[next + 1])
                        next += 2
                    }
                }
                PagePath.RECTANGLE -> {
                    val left = at[next]
                    val bottom = at[next + 1]
                    val right = left + at[next + 2]
                    val top = bottom + at[next + 3]
                    next += 4
                    ascii(" M ")
                    point(left, bottom)
                    ascii(" L ")
                    point(right, bottom).space()
                    point(right, top).space()
                    point(left, top).ascii(" Z")
                }
                else -> ascii(" Z")
            }
        }
        // Nothing at all is not a shape: a point has no inside either
        if (path.isEmpty) ascii(" M 0,0 L 0,0 Z")
        return this
    }

    private companion object {
        /** The smallest step numbers here can tell. */
        const val HAIR = 0.0001f
    }
}
