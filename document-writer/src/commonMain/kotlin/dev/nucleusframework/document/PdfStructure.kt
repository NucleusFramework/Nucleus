package dev.nucleusframework.document

/** What an element of the document's structure is. */
public enum class PdfRole(
    internal val pdfName: String,
) {
    /** A large division. */
    PART("Part"),

    /** A section. */
    SECTION("Sect"),

    /** A plain grouping. */
    DIVISION("Div"),

    /** A paragraph. */
    PARAGRAPH("P"),

    /** A heading of level 1. */
    HEADING_1("H1"),

    /** A heading of level 2. */
    HEADING_2("H2"),

    /** A heading of level 3. */
    HEADING_3("H3"),

    /** A heading of level 4. */
    HEADING_4("H4"),

    /** A heading of level 5. */
    HEADING_5("H5"),

    /** A heading of level 6. */
    HEADING_6("H6"),

    /** A list, of [LIST_ITEM]s. */
    LIST("L"),

    /** An item, of a [LABEL] and a [LIST_BODY]. */
    LIST_ITEM("LI"),

    /** The bullet or number of an item or a note. */
    LABEL("Lbl"),

    /** The text of an item. */
    LIST_BODY("LBody"),

    /** A table, of [TABLE_ROW]s. */
    TABLE("Table"),

    /** A row, of [TABLE_HEADER]s and [TABLE_CELL]s. */
    TABLE_ROW("TR"),

    /** The heading cell of a column. */
    TABLE_HEADER("TH"),

    /** A cell. */
    TABLE_CELL("TD"),

    /** A few words within a paragraph. */
    SPAN("Span"),

    /** A quotation within a paragraph. */
    QUOTE("Quote"),

    /** A quotation of its own. */
    BLOCK_QUOTE("BlockQuote"),

    /** A footnote or endnote. */
    NOTE("Note"),

    /** What points to a note or another place. */
    REFERENCE("Reference"),

    /** A link: its content, and its [PdfCanvas.link]. */
    LINK("Link"),

    /** An interactive field: its [PdfCanvas.field]. */
    FORM("Form"),

    /** A picture. Needs an alternative text. */
    FIGURE("Figure"),

    /** The caption of a figure or a table. */
    CAPTION("Caption"),

    /** A table of contents, of [CONTENTS_ENTRY]s. */
    CONTENTS("TOC"),

    /** An entry of the table of contents. */
    CONTENTS_ENTRY("TOCI"),

    /** Computer code. */
    CODE("Code"),
}

/** An element of the structure, or the document itself: receives its children in reading order. */
public class PdfStructureScope internal constructor(
    private val writer: PdfWriter,
    internal val element: Element,
    private val depth: Int,
) {
    internal class Element(
        val role: String,
        val alternative: String?,
        val language: String?,
    ) {
        /** [Element]s and [PdfContentRef]s. */
        val children = ArrayList<Any>()
        var id = 0
    }

    /**
     * Adds an element. [alternative] says what a picture shows; [language] is the element's when
     * it is not the document's.
     */
    public fun element(
        role: PdfRole,
        alternative: String? = null,
        language: String? = null,
        block: PdfStructureScope.() -> Unit,
    ) {
        writer.checkOpen()
        check(depth < MAX_DEPTH) { "The structure cannot be deeper than $MAX_DEPTH" }
        if (writer.options.universalAccessibility && role == PdfRole.FIGURE && alternative.isNullOrBlank()) {
            throw PdfConformanceException("PDF/UA needs an alternative text on every figure")
        }
        val child = Element(role.pdfName, alternative, language)
        PdfStructureScope(writer, child, depth + 1).block()
        element.children += child
    }

    /** Adds what [PdfCanvas.content], [PdfCanvas.link] or [PdfCanvas.field] gave. Each goes in the structure once. */
    public fun content(vararg refs: PdfContentRef) {
        writer.checkOpen()
        for (ref in refs) {
            require(ref.writer === writer) { "The content belongs to another document" }
            require(ref.page.committed) { "The content's page is not finished, or failed" }
            require(!ref.isPlaced) { "The content is already in the structure" }
            ref.isPlaced = true
            element.children += ref
        }
    }

    private companion object {
        /** Readers walk the tree recursively. */
        const val MAX_DEPTH = 64
    }
}

/** An entry of the outline, or its root: receives entries in order. */
public class PdfOutlineScope internal constructor(
    private val depth: Int,
) {
    internal class Entry(
        val title: String,
        val target: PdfTarget?,
        val expanded: Boolean,
        val children: List<Entry>,
    )

    internal val entries = ArrayList<Entry>()

    /**
     * Adds an entry leading to [target], and the entries [children] adds under it, shown at once
     * when [expanded].
     */
    public fun entry(
        title: String,
        target: PdfTarget? = null,
        expanded: Boolean = false,
        children: PdfOutlineScope.() -> Unit = {},
    ) {
        check(depth < MAX_DEPTH) { "The outline cannot be deeper than $MAX_DEPTH" }
        val scope = PdfOutlineScope(depth + 1).apply(children)
        entries += Entry(title.wellFormedTitle(), target, expanded, scope.entries)
    }

    private fun String.wellFormedTitle(): String = replace(CONTROLS, " ")

    private companion object {
        const val MAX_DEPTH = 64
        val CONTROLS = Regex("[\\u0000-\\u001F]+")
    }
}
