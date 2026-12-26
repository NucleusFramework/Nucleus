@file:Suppress("MagicNumber") // Buffer sizes, PDF operands

package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Bytes
import dev.nucleusframework.document.internal.PdfFile
import dev.nucleusframework.document.internal.wellFormed
import kotlin.math.abs

/**
 * Draws on a page of a PDF, or on a [group]: what any [PageCanvas] does, and what only a PDF holds.
 */
@Suppress("TooManyFunctions") // One per drawing operation.
public class PdfCanvas internal constructor(
    internal val writer: PdfWriter,
    internal val page: PageContent,
    width: Float,
    height: Float,
    private val toPage: PageMatrix,
    inGroup: Boolean,
    /** The page as it is in the file: larger than what is drawn on, for a printer's sheet. */
    private val sheet: PageSize? = null,
) : PageCanvas(width, height) {
    override val owner: Any get() = writer
    internal val out = Bytes(1 shl 12)
    internal val resources = Resources()

    /** What a reader's graphics state holds: only changes are written. */
    private class State(
        var matrix: PageMatrix,
        var fill: PagePaint? = PagePaint.Black,
        var stroke: PagePaint? = PagePaint.Black,
        var strokeStyle: PageStroke? = null,
        var fillOpacity: Float = 1f,
        var strokeOpacity: Float = 1f,
        var blend: PdfBlendMode = PdfBlendMode.NORMAL,
    ) {
        fun copy() = State(matrix, fill, stroke, strokeStyle, fillOpacity, strokeOpacity, blend)
    }

    // A group is drawn with whatever colors are set where it is placed: it can assume none
    private var state =
        if (inGroup) {
            State(
                PageMatrix.Identity,
                fill = null,
                stroke = null,
            )
        } else {
            State(PageMatrix.Identity)
        }
    private val saved = ArrayList<State>()
    private var open = true
    private var tagged = false

    /** What is drawn is part of something else, tagged or not where it is used. */
    internal fun withoutTags() {
        tagged = true
    }

    override fun checkOpen(): Unit =
        check(open) {
            "This canvas is only usable inside its block, and not while a group is drawn"
        }

    // ------------------------------------------------------------ state

    override fun save() {
        checkOpen()
        saved += state
        state = state.copy()
        out.ascii("q\n")
    }

    override fun restore() {
        out.ascii("Q\n")
        state = saved.removeAt(saved.lastIndex)
    }

    override fun transform(matrix: PageMatrix) {
        checkOpen()
        // A matrix that flattens everything makes readers divide by zero
        require(matrix.isInvertible) { "The transformation flattens what it is applied to" }
        val combined = matrix.then(state.matrix)
        state.matrix = combined
        with(matrix) { for (v in listOf(a, b, c, d, e, f)) out.exact(v).space() }
        out.ascii("cm\n")
    }

    override fun clip(
        path: PagePath,
        evenOdd: Boolean,
    ) {
        checkOpen()
        // An empty path clips everything out, but the operator needs one
        if (path.isEmpty) out.ascii("0 0 0 0 re\n") else out.path(path)
        out.ascii(if (evenOdd) "W* n\n" else "W n\n")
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
        graphicsState()
    }

    /** Sets how what follows mixes with what is under it. */
    public fun blend(mode: PdfBlendMode) {
        checkOpen()
        state.blend = mode
        graphicsState()
    }

    private fun graphicsState() {
        page.usesTransparency = true
        val id = writer.graphicsState(state.fillOpacity, state.strokeOpacity, state.blend)
        resources.graphicsStates += id
        out.ascii("/G").int(id).ascii(" gs\n")
    }

    // ------------------------------------------------------------ shapes

    override fun fill(
        path: PagePath,
        paint: PagePaint,
        evenOdd: Boolean,
    ) {
        checkOpen()
        if (path.isEmpty) return
        writer.checkPaint(paint)
        fillPaint(paint)
        drawing {
            out.path(path)
            out.ascii(if (evenOdd) "f*\n" else "f\n")
        }
    }

    override fun stroke(
        path: PagePath,
        paint: PagePaint,
        stroke: PageStroke,
    ) {
        checkOpen()
        if (path.isEmpty) return
        writer.checkPaint(paint)
        strokePaint(paint)
        strokeStyle(stroke)
        drawing {
            out.path(path)
            out.ascii("S\n")
        }
    }

    private fun fillPaint(paint: PagePaint) {
        if (state.fill == paint) return
        paint(paint, stroke = false)
        // A gradient is placed by the transformation of the moment: it is written each time
        state.fill = paint as? PagePaint.Color
    }

    private fun strokePaint(paint: PagePaint) {
        if (state.stroke == paint) return
        paint(paint, stroke = true)
        state.stroke = paint as? PagePaint.Color
    }

    private fun paint(
        paint: PagePaint,
        stroke: Boolean,
    ) {
        when (paint) {
            is PagePaint.Color -> {
                paint.operands(out)
                out.ascii(paint.operator(stroke)).ascii("\n")
            }
            is PagePaint.Gradient -> pattern(writer.gradient(paint, state.matrix), stroke)
            is PagePaint.Tile -> {
                if (paint.usesTransparency) page.usesTransparency = true
                pattern(writer.pattern(paint, state.matrix), stroke)
            }
        }
    }

    private fun pattern(
        id: Int,
        stroke: Boolean,
    ) {
        resources.patterns += id
        out.ascii(if (stroke) "/Pattern CS" else "/Pattern cs")
        out.ascii("/P").int(id).ascii(if (stroke) " SCN\n" else " scn\n")
    }

    private fun strokeStyle(style: PageStroke) {
        val old = state.strokeStyle
        if (old === style) return
        out
            .number(style.width)
            .ascii(" w ")
            .int(style.cap.ordinal)
            .ascii(" J ")
            .int(style.join.ordinal)
            .ascii(" j ")
        out.number(style.miterLimit).ascii(" M [")
        for (d in style.dash) out.number(d).space()
        out.ascii("] ").number(style.dashPhase).ascii(" d\n")
        state.strokeStyle = style
    }

    // ------------------------------------------------------------ images and groups

    override fun image(
        image: DocumentImage,
        rectangle: PageRectangle,
    ) {
        checkOpen()
        require(image is PdfImage && image.owner === writer) { "The image belongs to another document" }
        if (rectangle.width == 0f || rectangle.height == 0f) return
        if (image.hasAlpha) page.usesTransparency = true
        resources.objects += image.id
        drawing {
            out
                .ascii("q ")
                .number(rectangle.width)
                .ascii(" 0 0 ")
                .number(rectangle.height)
                .space()
            out
                .number(rectangle.left)
                .space()
                .number(rectangle.bottom)
                .ascii(" cm/X")
                .int(image.id)
                .ascii(" Do Q\n")
        }
    }

    override fun drawing(
        drawing: DocumentDrawing,
        x: Float,
        y: Float,
        scale: Float,
    ) {
        checkOpen()
        require(drawing is PdfDrawing && drawing.owner === writer) { "The drawing belongs to another document" }
        if (drawing.usesTransparency) page.usesTransparency = true
        resources.objects += drawing.id
        state {
            transform(PageMatrix(scale, 0f, 0f, scale, x, y))
            drawing { out.ascii("/X").int(drawing.id).ascii(" Do\n") }
        }
    }

    /**
     * Draws [block] apart, then the whole at once with [opacity] and [blend]: overlapping shapes
     * do not show through each other, as they do with [opacity] set on each.
     */
    public fun group(
        opacity: Float = 1f,
        blend: PdfBlendMode = PdfBlendMode.NORMAL,
        block: PdfCanvas.() -> Unit,
    ) {
        checkOpen()
        fraction(opacity, "opacity")
        val form = apart(block)
        page.usesTransparency = true
        resources.objects += form.id
        state {
            opacity(opacity)
            blend(blend)
            drawing { out.ascii("/X").int(form.id).ascii(" Do\n") }
        }
    }

    /**
     * Draws [content] through [mask]: it shows where the mask is white, hides where it is black or
     * empty, and is as clear as the mask's grays between. A gradient there makes it fade.
     */
    public fun masked(
        mask: PdfCanvas.() -> Unit,
        content: PdfCanvas.() -> Unit,
    ) {
        checkOpen()
        val detached = page.isDetached
        page.isDetached = true
        val form =
            try {
                apart(mask)
            } finally {
                page.isDetached = detached
            }
        page.usesTransparency = true
        state {
            val id = writer.reserve()
            page.masks += id to form.id
            resources.graphicsStates += id
            out.ascii("/G").int(id).ascii(" gs\n")
            content()
        }
    }

    /** Draws [block] on a canvas of its own, this one waiting. */
    private fun apart(block: PdfCanvas.() -> Unit): PageContent.Form {
        check(page.groupDepth < MAX_GROUP_DEPTH) { "Groups cannot be nested deeper than $MAX_GROUP_DEPTH" }
        val matrix = state.matrix.then(toPage)
        val canvas = PdfCanvas(writer, page, width, height, matrix, inGroup = true, sheet)
        // Its content belongs to what this canvas is tagging, or to nothing
        canvas.tagged = true
        page.groupDepth++
        open = false
        try {
            canvas.run(block)
        } finally {
            open = true
            page.groupDepth--
        }
        val box = matrix.inverseBounds(PageRectangle(0f, 0f, sheet?.width ?: width, sheet?.height ?: height))
        return PageContent.Form(writer.reserve(), box, canvas.out, canvas.resources).also { page.forms += it }
    }

    internal fun run(block: PdfCanvas.() -> Unit) {
        try {
            block()
        } finally {
            open = false
        }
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
    ): Unit = glyphs(font, size, x, y, text, glyphs, paint, PdfTextMode.FILL)

    /** [glyphs], painted as [mode] tells: outlined with [stroke], or not at all. */
    @Suppress("LongParameterList") // What a run of glyphs is.
    public fun glyphs(
        font: DocumentFont,
        size: Float,
        x: Float,
        y: Float,
        text: String,
        glyphs: List<PageGlyph>,
        paint: PagePaint = PagePaint.Black,
        mode: PdfTextMode,
        stroke: PageStroke? = null,
    ) {
        checkOpen()
        checkText(font, size, x, y)
        writer.checkPaint(paint)
        font as PdfFont
        for (g in glyphs) {
            checkGlyph(font, g, x, y, text)
            if (g.id == 0 && mode != PdfTextMode.INVISIBLE) {
                writer.checkMissingGlyph(font, text.substring(g.textStart, g.textEnd))
            }
        }
        if (glyphs.isEmpty()) return
        val texts = clusterTexts(font, text, glyphs)
        // Standards want a character behind every glyph: one that shows nothing and joins words
        val silent = if (writer.needsUnicode) WORD_JOINER else ""
        val (speaking, mute) = glyphs.indices.partition { texts[it] != null }
        val codes = IntArray(glyphs.size) { font.code(glyphs[it].id, texts[it] ?: silent) }
        show(font, size, paint, mode, stroke) {
            // Marks after the letters: the line reads as letters side by side
            run(font, size, x, y, glyphs, codes, speaking)
            run(font, size, x, y, glyphs, codes, mute)
        }
    }

    /**
     * What each glyph reads as: the widest of a cluster says all of it, the others nothing. A
     * letter and its marks are one cluster, even when the shaper tells them apart: readers put
     * together what they copy from positions, and a mark on its own looks like a gap to them.
     */
    private fun clusterTexts(
        font: PdfFont,
        text: String,
        glyphs: List<PageGlyph>,
    ): Array<String?> {
        val texts = arrayOfNulls<String>(glyphs.size)
        var i = 0
        while (i < glyphs.size) {
            val start = clusterStart(text, glyphs[i])
            var textEnd = glyphs[i].textEnd
            var end = i + 1
            while (end < glyphs.size &&
                clusterStart(text, glyphs[end]) == start &&
                isSameCluster(glyphs[i], glyphs[end], start)
            ) {
                textEnd = maxOf(textEnd, glyphs[end].textEnd)
                end++
            }
            var carrier = i
            for (g in i + 1 until end) {
                if (font.file.advance(glyphs[g].id) >
                    font.file.advance(glyphs[carrier].id)
                ) {
                    carrier = g
                }
            }
            val whole = text.substring(start, minOf(textEnd, start + DocumentFont.MAX_GLYPH_TEXT)).wellFormed()
            if (whole.isNotEmpty()) texts[carrier] = whole
            i = end
        }
        return texts
    }

    /** Glyphs without text are each their own; others are together when they start on the same letter. */
    private fun isSameCluster(
        a: PageGlyph,
        b: PageGlyph,
        start: Int,
    ): Boolean = a.textEnd > start && b.textEnd > start && a.textStart != a.textEnd && b.textStart != b.textEnd

    private fun clusterStart(
        text: String,
        glyph: PageGlyph,
    ): Int {
        var start = glyph.textStart
        if (glyph.textEnd == start) return start
        while (start > 0 && text[start].category in MARKS) start--
        return start
    }

    private inline fun show(
        font: PdfFont,
        size: Float,
        paint: PagePaint,
        mode: PdfTextMode,
        stroke: PageStroke?,
        glyphs: () -> Unit,
    ) {
        when (mode) {
            PdfTextMode.FILL -> fillPaint(paint)
            PdfTextMode.STROKE -> {
                strokePaint(paint)
                strokeStyle(stroke ?: PageStroke(size / DEFAULT_OUTLINE))
            }
            PdfTextMode.INVISIBLE -> Unit
        }
        resources.fonts += font.id
        drawing {
            out
                .ascii("BT/F")
                .int(font.id)
                .space()
                .exact(size)
                .ascii(" Tf ")
            if (mode != PdfTextMode.FILL) out.int(mode.code).ascii(" Tr ")
            glyphs()
            // The rendering mode outlives the text object
            out.ascii(if (mode != PdfTextMode.FILL) "0 Tr ET\n" else "ET\n")
        }
    }

    /** Draws the glyphs [order] names. */
    @Suppress("LongParameterList") // What a run of glyphs is.
    private fun run(
        font: PdfFont,
        size: Float,
        x: Float,
        y: Float,
        glyphs: List<PageGlyph>,
        codes: IntArray,
        order: List<Int>,
    ) {
        var i = 0
        while (i < order.size) {
            val first = glyphs[order[i]]
            out
                .ascii("1 0 0 1 ")
                .number(x + first.x)
                .space()
                .number(y + first.y)
                .ascii(" Tm[<")
            // Where the reader's pen is, in thousandths of the size: only differences are written
            var pen = 0.0
            var next = i
            while (next < order.size && glyphs[order[next]].y == first.y) {
                val wanted = (glyphs[order[next]].x.toDouble() - first.x) * THOUSAND / size
                val move = pen - wanted
                if (abs(move) >= MIN_MOVE) {
                    // Too far for one number: a new line matrix
                    if (abs(move) > MAX_MOVE) break
                    val written = Bytes.toUnits(move).toDouble() / Bytes.NUMBER_SCALE
                    out.byte('>'.code).number(written).byte('<'.code)
                    pen -= written
                }
                val code = codes[order[next]]
                out.hex16(code)
                pen += font.codeWidth(code)
                next++
            }
            out.ascii(">]TJ\n")
            i = next
        }
    }

    // ------------------------------------------------------------ links

    /**
     * Makes [rectangle] a link to [target]; draws nothing. [description] says where it leads to
     * those who do not see it. The result goes in a [PdfRole.LINK] of [PdfWriter.structure].
     */
    public fun link(
        rectangle: PageRectangle,
        target: PdfTarget,
        description: String? = null,
    ): PdfContentRef {
        checkOpen()
        check(!page.isDetached) { "A tile or a mask cannot have links" }
        val placed = toPage.bounds(state.matrix.bounds(rectangle))
        val ref = PdfContentRef(writer, page, -1, writer.reserve())
        page.links += PageContent.Link(ref, placed, target, description?.wellFormed())
        return ref
    }

    /**
     * Places an interactive [field] on [rectangle], drawn with its first value. Names are unique in
     * a document, but for the buttons of a radio group. The result goes in a [PdfRole.FORM] of
     * [PdfWriter.structure].
     */
    public fun field(
        rectangle: PageRectangle,
        field: PdfField,
    ): PdfContentRef {
        checkOpen()
        check(!page.isDetached) { "A tile or a mask cannot have fields" }
        writer.checkField(field, page.widgets)
        val placed = toPage.bounds(state.matrix.bounds(rectangle))
        require(placed.width >= MIN_FIELD && placed.height >= MIN_FIELD) { "A field needs some room, not $placed" }
        // The faces are drawn before the field exists: a font may lack a character
        val faces =
            FieldFaces.draw(field, placed.width, placed.height) { draw ->
                val canvas = PdfCanvas(writer, page, placed.width, placed.height, PageMatrix.Identity, inGroup = true)
                canvas.tagged = true
                canvas.run(draw)
                val box = PageRectangle(0f, 0f, placed.width, placed.height)
                PageContent.Form(writer.reserve(), box, canvas.out, canvas.resources)
            }
        val ref = PdfContentRef(writer, page, -1, writer.reserve())
        page.widgets += Widget(ref, field, placed, faces)
        return ref
    }

    // ------------------------------------------------------------ accessibility

    /**
     * Marks what [block] draws as one piece of the document's content, to be placed in
     * [PdfWriter.structure]. What is drawn outside of any is decoration to screen readers. Not in
     * a [group], nor inside another; needs [PdfWriterOptions.tagged].
     */
    public fun content(block: PdfCanvas.() -> Unit): PdfContentRef {
        checkOpen()
        check(writer.options.tagged) { "Marking content needs PdfWriterOptions(tagged = true)" }
        check(!tagged) { "Content cannot be marked inside a group or other marked content" }
        val number = page.contentCount++
        out.ascii("/Span<</MCID ").int(number).ascii(">>BDC\n")
        tagged = true
        try {
            state(block)
        } finally {
            tagged = false
            out.ascii("EMC\n")
        }
        return PdfContentRef(writer, page, number, 0)
    }

    private inline fun drawing(draw: () -> Unit) {
        if (tagged || !writer.options.tagged) return draw()
        out.ascii("/Artifact BMC\n")
        draw()
        out.ascii("EMC\n")
    }

    /** Matrices need more digits than coordinates: a small scale would lose its precision. */
    private fun Bytes.exact(value: Float): Bytes {
        val v = value.toDouble()
        if (v == 0.0 || abs(v) >= 1) return number(v)
        if (v < 0) byte('-'.code)
        val units = (abs(v) * EXACT_SCALE + 0.5).toLong()
        if (units == EXACT_SCALE) return byte('1'.code)
        return ascii("0.").ascii(
            units
                .toString()
                .padStart(EXACT_DIGITS, '0')
                .trimEnd('0')
                .ifEmpty { "0" },
        )
    }

    internal companion object {
        private const val THOUSAND = 1000.0

        /** A ten-thousandth of the font size: far under what a reader can show. */
        private const val MIN_MOVE = 0.1
        private const val MAX_MOVE = 30_000.0
        private const val DEFAULT_OUTLINE = 30
        private val MARKS =
            setOf(CharCategory.NON_SPACING_MARK, CharCategory.ENCLOSING_MARK, CharCategory.COMBINING_SPACING_MARK)
        private const val WORD_JOINER = "\u2060"
        private const val EXACT_DIGITS = 9
        private const val EXACT_SCALE = 1_000_000_000L

        /** Readers draw groups recursively. */
        private const val MAX_GROUP_DEPTH = 24
        private const val MIN_FIELD = 1f
    }
}

/** What a page or a group draws with, by object number. */
internal class Resources {
    val fonts = LinkedHashSet<Int>()
    val objects = LinkedHashSet<Int>()
    val graphicsStates = LinkedHashSet<Int>()
    val patterns = LinkedHashSet<Int>()

    fun write(out: Bytes) {
        out.ascii("/Resources<<")
        entries(out, "/Font", 'F', fonts)
        entries(out, "/XObject", 'X', objects)
        entries(out, "/ExtGState", 'G', graphicsStates)
        entries(out, "/Pattern", 'P', patterns)
        out.ascii(">>")
    }

    private fun entries(
        out: Bytes,
        name: String,
        prefix: Char,
        ids: Set<Int>,
    ) {
        if (ids.isEmpty()) return
        out.ascii(name).ascii("<<")
        for (id in ids) {
            out
                .byte('/'.code)
                .byte(prefix.code)
                .int(id)
                .space()
                .ref(id)
        }
        out.ascii(">>")
    }
}

/** What a page gathers while it is drawn; it reaches the document only if its block succeeds. */
internal class PageContent(
    val id: Int,
) {
    /** A drawing kept apart from the page's: a group, a mask, a field's face. */
    class Form(
        val id: Int,
        /** What it may cover, in its own coordinates. */
        val box: PageRectangle,
        val content: Bytes,
        val resources: Resources,
    )

    class Link(
        val ref: PdfContentRef,
        val rectangle: PageRectangle,
        val target: PdfTarget,
        val description: String?,
    )

    val forms = ArrayList<Form>()
    val widgets = ArrayList<Widget>()

    /** Graphics states, and the form each masks with. */
    val masks = ArrayList<Pair<Int, Int>>()

    /** A tile or a mask is drawn, which can hold neither links nor fields. */
    var isDetached = false
    val links = ArrayList<Link>()
    var contentCount = 0
    var usesTransparency = false
    var groupDepth = 0

    /** Whether the page is part of the document. */
    var committed = false

    /** The page's place in the structure's parent tree. */
    var structureIndex = -1
}

internal fun writeForm(
    file: PdfFile,
    form: PageContent.Form,
    isGroup: Boolean = true,
) {
    file.stream(form.id, form.content.data, form.content.size) {
        ascii("/Type/XObject/Subtype/Form/BBox[")
        with(form.box) { for (v in listOf(left, bottom, right, top)) number(v).space() }
        ascii("]")
        if (isGroup) ascii("/Group<</S/Transparency/CS/DeviceRGB/I true>>")
        form.resources.write(this)
    }
}

/** A drawing the pages of a PDF refer to: object [id]. */
internal class PdfDrawing(
    owner: PdfWriter,
    val id: Int,
    val usesTransparency: Boolean,
) : DocumentDrawing(owner)

/** The operators that draw [path]. */
private fun Bytes.path(path: PagePath) {
    var at = 0
    for (verb in path.verbs) {
        val (count, operator) =
            when (verb) {
                PagePath.MOVE -> 2 to "m\n"
                PagePath.LINE -> 2 to "l\n"
                PagePath.CURVE -> 6 to "c\n"
                PagePath.RECTANGLE -> 4 to "re\n"
                else -> 0 to "h\n"
            }
        repeat(count) { number(path.coordinates[at++]).space() }
        ascii(operator)
    }
}

/** A piece of a page, for [PdfWriter.structure]: what [PdfCanvas.content] marked, or a [PdfCanvas.link]. */
public class PdfContentRef internal constructor(
    internal val writer: PdfWriter,
    internal val page: PageContent,
    /** Its number among the page's marked contents, or -1 for a link. */
    internal val number: Int,
    /** The link's annotation, or 0. */
    internal val annotation: Int,
) {
    internal var parent: Int = 0
    internal var isPlaced: Boolean = false
}

/** Where a link or an outline entry leads. */
public sealed class PdfTarget {
    internal class Page(
        val index: Int,
        val top: Float?,
    ) : PdfTarget()

    internal class Named(
        val name: String,
    ) : PdfTarget()

    internal class Uri(
        val uri: String,
    ) : PdfTarget()

    /** The kinds of target. */
    public companion object {
        /**
         * Page [index], from 0, showing [top] (points from its bottom) at the top of the window,
         * or the whole page. The page may come later, but must exist when the document ends.
         */
        public fun page(
            index: Int,
            top: Float? = null,
        ): PdfTarget {
            require(index >= 0) { "A page index cannot be negative, was $index" }
            return Page(index, top?.let { coordinate(it, "top") })
        }

        /** The place [PdfWriter.destination] names [name], maybe later. */
        public fun named(name: String): PdfTarget = Named(name.wellFormed())

        /** A web or mail address; characters an address cannot have are percent-encoded. */
        public fun uri(uri: String): PdfTarget {
            require(uri.isNotBlank()) { "A link needs an address" }
            val out = StringBuilder(uri.length)
            for (b in uri.wellFormed().encodeToByteArray()) {
                val c = b.toInt() and 0xFF
                if (c in '!'.code..'~'.code && c.toChar() !in "<>\"{}|\\^`") {
                    out.append(c.toChar())
                } else {
                    out.append('%').append(c.toString(HEX).uppercase().padStart(2, '0'))
                }
            }
            return Uri(out.toString())
        }

        private const val HEX = 16
    }
}
