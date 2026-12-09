package dev.nucleusframework.pdf

import kotlinx.serialization.Serializable

/** A rectangle in PDF page coordinates (points, origin bottom-left, y up). */
@Serializable
public data class PdfRect(
    val left: Float,
    val bottom: Float,
    val right: Float,
    val top: Float,
) {
    /** `right - left`. */
    val width: Float get() = right - left

    /** `top - bottom`. */
    val height: Float get() = top - bottom
}

/** A point in PDF page coordinates. */
@Serializable
public data class PdfPoint(
    val x: Float,
    val y: Float,
)

/**
 * The four corners of a text markup's quadrilateral (a highlight per line), in the order PDF
 * stores them: upper-left, upper-right, lower-left, lower-right.
 */
@Serializable
public data class PdfQuad(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val x3: Float,
    val y3: Float,
    val x4: Float,
    val y4: Float,
) {
    /** The quadrilateral's bounding box. */
    val bounds: PdfRect
        get() =
            PdfRect(
                left = minOf(x1, x2, x3, x4),
                bottom = minOf(y1, y2, y3, y4),
                right = maxOf(x1, x2, x3, x4),
                top = maxOf(y1, y2, y3, y4),
            )

    /** Quads made from rectangles. */
    public companion object {
        /** The quad covering [rect]. */
        public fun of(rect: PdfRect): PdfQuad =
            PdfQuad(rect.left, rect.top, rect.right, rect.top, rect.left, rect.bottom, rect.right, rect.bottom)
    }
}

/** An sRGB color, each channel 0..255. */
@Serializable
public data class PdfColor(
    val red: Int,
    val green: Int,
    val blue: Int,
    val alpha: Int = 255,
) {
    /** Common colors. */
    public companion object {
        /** A highlighter's yellow, what [PdfDocument.markText] marks text with by default. */
        public val HIGHLIGHT: PdfColor = PdfColor(255, 235, 59)
    }
}

/** An entry of the document outline (its table of contents), with its children. */
@Serializable
public data class PdfBookmark(
    val title: String,
    /** The page it goes to, or -1 when it has no destination in this document. */
    val pageIndex: Int,
    /** The URI it opens, for a URI action. */
    val uri: String? = null,
    val children: List<PdfBookmark> = emptyList(),
)

/** A match of [PdfDocument.search]: [charCount] characters from [charIndex] on [pageIndex]. */
@Serializable
public data class PdfSearchMatch(
    val pageIndex: Int,
    val charIndex: Int,
    val charCount: Int,
    /** One rectangle per line the match spans, in page coordinates. */
    val rects: List<PdfRect>,
)

/**
 * Document-wide facts. [permissions] is the raw `P` value of the encryption dictionary
 * (`0xFFFFFFFF` when unencrypted); [PdfPermission] tests its bits.
 */
@Serializable
public data class PdfDocumentInfo(
    /** The PDF version × 10 (17 for PDF 1.7), 0 for a document created in memory. */
    val fileVersion: Int,
    val permissions: Long,
    /** The standard security handler's revision, -1 when unencrypted. */
    val securityHandlerRevision: Int,
    /** `PAGEMODE_*` of the catalog: how a viewer should open the document. */
    val pageMode: Int,
    val isTagged: Boolean,
    val hasValidCrossReferenceTable: Boolean,
    val attachmentCount: Int,
    val signatureCount: Int,
) {
    /** Whether [permission] is granted. */
    public fun allows(permission: PdfPermission): Boolean = permissions and permission.bit != 0L
}

/** The bits of [PdfDocumentInfo.permissions] (PDF 32000-1, table 22). */
@Suppress("MagicNumber") // The bit positions of the specification's table.
public enum class PdfPermission(
    internal val bit: Long,
) {
    /** Print. */
    PRINT(1L shl 2),

    /** Modify the contents. */
    MODIFY(1L shl 3),

    /** Copy or extract text and graphics. */
    COPY(1L shl 4),

    /** Add or modify annotations, fill form fields. */
    ANNOTATE(1L shl 5),

    /** Fill form fields, even without [ANNOTATE]. */
    FILL_FORMS(1L shl 8),

    /** Extract for accessibility. */
    EXTRACT_FOR_ACCESSIBILITY(1L shl 9),

    /** Insert, rotate and delete pages. */
    ASSEMBLE(1L shl 10),

    /** Print at full quality. */
    PRINT_HIGH_QUALITY(1L shl 11),
}

/** A file embedded in the document; its bytes come from [PdfDocument.attachmentBytes]. */
@Serializable
public data class PdfAttachment(
    val index: Int,
    val name: String,
)

/** A digital signature of the document (not verified: PDFium only reads it). */
@Serializable
public data class PdfSignature(
    val index: Int,
    val reason: String?,
    /** As written in the signature, `D:YYYYMMDDHHMMSS+HH'mm'`. */
    val signingTime: String?,
    val subFilter: String?,
    /** The size of the PKCS#7 / CMS blob. */
    val contentsSize: Int,
    /** The DocMDP permission, 1..3, or 0 when there is none. */
    val docMdpPermission: Int,
)

/** Annotation subtypes (`FPDF_ANNOT_*`). */
public enum class PdfAnnotationType {
    /** Not one PDFium knows. */
    UNKNOWN,

    /** A sticky note. */
    TEXT,

    /** A link. */
    LINK,

    /** Text drawn on the page. */
    FREE_TEXT,

    /** A line. */
    LINE,

    /** A rectangle. */
    SQUARE,

    /** An ellipse. */
    CIRCLE,

    /** A closed polygon. */
    POLYGON,

    /** An open polyline. */
    POLYLINE,

    /** A text highlight. */
    HIGHLIGHT,

    /** A text underline. */
    UNDERLINE,

    /** A squiggly text underline. */
    SQUIGGLY,

    /** A text strike-out. */
    STRIKEOUT,

    /** A rubber stamp. */
    STAMP,

    /** A caret. */
    CARET,

    /** Freehand strokes. */
    INK,

    /** The popup of another annotation. */
    POPUP,

    /** An attached file. */
    FILE_ATTACHMENT,

    /** A sound. */
    SOUND,

    /** A movie. */
    MOVIE,

    /** A form field's widget. */
    WIDGET,

    /** A screen. */
    SCREEN,

    /** A printer's mark. */
    PRINTER_MARK,

    /** A trap network. */
    TRAP_NET,

    /** A watermark. */
    WATERMARK,

    /** 3D. */
    THREED,

    /** Rich media. */
    RICH_MEDIA,

    /** An XFA widget. */
    XFA_WIDGET,

    /** A redaction. */
    REDACT,
}

/** Form field types (`FPDF_FORMFIELD_*`). */
public enum class PdfFormFieldType {
    /** Unknown. */
    UNKNOWN,

    /** A push button. */
    PUSH_BUTTON,

    /** A check box. */
    CHECKBOX,

    /** A radio button. */
    RADIO_BUTTON,

    /** A combo box. */
    COMBO_BOX,

    /** A list box. */
    LIST_BOX,

    /** A text field. */
    TEXT_FIELD,

    /** A signature field. */
    SIGNATURE,
}

/** An option of a combo box or list box. */
@Serializable
public data class PdfFormOption(
    val label: String,
    val isSelected: Boolean,
)

/** The form field behind a [PdfAnnotationType.WIDGET] annotation. */
@Serializable
public data class PdfFormField(
    val name: String,
    val type: PdfFormFieldType,
    val value: String,
    /** `FPDF_FORMFLAG_*` bits (read-only, required, multiline, password, ...). */
    val flags: Int,
    val isChecked: Boolean,
    val options: List<PdfFormOption>,
    /** The field's tooltip (`TU`). */
    val alternateName: String?,
    /** The index of this widget among its field's controls (radio buttons). */
    val controlIndex: Int,
) {
    /** `FPDF_FORMFLAG_READONLY`. */
    val isReadOnly: Boolean get() = flags and 1 != 0

    /** `FPDF_FORMFLAG_REQUIRED`. */
    val isRequired: Boolean get() = flags and 2 != 0
}

/** An annotation of a page, as [PdfDocument.annotations] reads it. */
@Serializable
public data class PdfAnnotation(
    /** Its index on the page: it shifts when an annotation before it is removed. */
    val index: Int,
    val type: PdfAnnotationType,
    val rect: PdfRect,
    val contents: String?,
    /** `T`, the author. */
    val author: String?,
    /** The stroke color (`C`), when set. */
    val color: PdfColor?,
    /** The interior color (`IC`), when set. */
    val interiorColor: PdfColor?,
    /** Text markup quadrilaterals (highlight, underline, ...). */
    val quadPoints: List<PdfQuad>,
    /** `FPDF_ANNOT_FLAG_*` bits. */
    val flags: Int,
    /** The form field, for a widget. */
    val formField: PdfFormField?,
)

/**
 * A new annotation for [PdfDocument.addAnnotation]. PDFium draws the appearance of text markups,
 * squares, circles, ink and notes itself when rendering with annotations.
 */
@Serializable
public data class PdfAnnotationSpec(
    val type: PdfAnnotationType,
    val rect: PdfRect,
    val color: PdfColor? = null,
    val interiorColor: PdfColor? = null,
    val contents: String? = null,
    val author: String? = null,
    /** For text markups: one quad per line. */
    val quadPoints: List<PdfQuad> = emptyList(),
    /** For [PdfAnnotationType.INK]: the strokes. */
    val inkStrokes: List<List<PdfPoint>> = emptyList(),
    /** The border width, for shapes and ink. */
    val borderWidth: Float? = null,
)

/** Changes to an existing annotation; null leaves a property as it is. */
@Serializable
public data class PdfAnnotationUpdate(
    val rect: PdfRect? = null,
    val color: PdfColor? = null,
    val interiorColor: PdfColor? = null,
    val contents: String? = null,
    val author: String? = null,
)

/** How [PdfDocument.save] writes the document. */
@Serializable
public data class PdfSaveOptions(
    /** Appends the changes to the original bytes (keeps signatures valid). */
    val incremental: Boolean = false,
    /** Drops the encryption. */
    val removeSecurity: Boolean = false,
    /** Writes this PDF version × 10 (17 for 1.7), or keeps the document's. */
    val version: Int? = null,
)

/** The standard 14 fonts every PDF reader has, for [PdfDocument.addText]. */
public enum class PdfStandardFont(
    internal val pdfName: String,
) {
    /** Helvetica. */
    HELVETICA("Helvetica"),

    /** Helvetica Bold. */
    HELVETICA_BOLD("Helvetica-Bold"),

    /** Helvetica Oblique. */
    HELVETICA_OBLIQUE("Helvetica-Oblique"),

    /** Times Roman. */
    TIMES_ROMAN("Times-Roman"),

    /** Times Bold. */
    TIMES_BOLD("Times-Bold"),

    /** Times Italic. */
    TIMES_ITALIC("Times-Italic"),

    /** Courier. */
    COURIER("Courier"),

    /** Courier Bold. */
    COURIER_BOLD("Courier-Bold"),

    /** Symbol. */
    SYMBOL("Symbol"),

    /** Zapf Dingbats. */
    ZAPF_DINGBATS("ZapfDingbats"),
}

/**
 * An input event for the document's interactive form, in page coordinates
 * ([PdfDocument.formEvent]): what a viewer forwards so a user can fill fields in place.
 */
@Serializable
public sealed interface PdfFormEvent {
    /** `FWL_EVENTFLAG_*` bits: 1 shift, 2 control, 4 alt, 8 meta. */
    public val modifiers: Int

    /** The primary button pressed at ([x], [y]). */
    @Serializable
    public data class MouseDown(
        val x: Float,
        val y: Float,
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** The primary button released at ([x], [y]). */
    @Serializable
    public data class MouseUp(
        val x: Float,
        val y: Float,
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** The pointer moved to ([x], [y]). */
    @Serializable
    public data class MouseMove(
        val x: Float,
        val y: Float,
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** A double click at ([x], [y]). */
    @Serializable
    public data class DoubleClick(
        val x: Float,
        val y: Float,
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** A key pressed: [keyCode] is a Windows virtual-key code (`FWL_VKEY_*`). */
    @Serializable
    public data class KeyDown(
        val keyCode: Int,
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** A key released. */
    @Serializable
    public data class KeyUp(
        val keyCode: Int,
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** A character typed (a UTF-16 unit). */
    @Serializable
    public data class Char(
        val char: Int,
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** Replaces the focused field's selection with [text] (paste, IME commit). */
    @Serializable
    public data class ReplaceSelection(
        val text: String,
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** Selects all the focused field's text. */
    @Serializable
    public data class SelectAll(
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** Undoes the last edit of the focused field. */
    @Serializable
    public data class Undo(
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** Redoes it. */
    @Serializable
    public data class Redo(
        override val modifiers: Int = 0,
    ) : PdfFormEvent

    /** Takes the focus away from the focused field, committing its value. */
    @Serializable
    public data class KillFocus(
        override val modifiers: Int = 0,
    ) : PdfFormEvent
}

/** What a [PdfFormEvent] did. */
@Serializable
public data class PdfFormEventResult(
    /** Whether the form consumed the event. */
    val handled: Boolean,
    /** The pages PDFium asked to repaint. */
    val invalidatedPages: List<Int>,
    /** Whether a field's value changed. */
    val changed: Boolean,
    /** The annotation index of the focused widget on the event's page, -1 when none. */
    val focusedAnnotationIndex: Int,
    /** The focused text field's text, when one has the focus. */
    val focusedText: String?,
    /** The selected text in the focused field. */
    val selectedText: String?,
    /** URIs the form's actions asked to open. */
    val uris: List<String>,
    /** A page the form's actions asked to go to, or -1. */
    val goToPage: Int,
    /** The cursor PDFium asked for (`FXCT_*`). */
    val cursor: Int,
)
