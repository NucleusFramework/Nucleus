// Layout of the fields' faces, and the flags of ISO 32000-1, 12.7.
@file:Suppress("MagicNumber")

package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Bytes

/** An interactive form field, placed on a page by [PdfCanvas.field]. Its value shows in the font it is given. */
public sealed class PdfField(
    internal val name: String,
    internal val description: String?,
    internal val required: Boolean,
    internal val readOnly: Boolean,
) {
    init {
        require(name.isNotBlank() && '.' !in name) { "A field's name cannot be empty nor have a dot, was '$name'" }
    }

    internal val commonFlags: Int get() = (if (readOnly) 1 else 0) or (if (required) 2 else 0)

    /** A text to fill in, [value] at first. [description] is what screen readers and tooltips say. */
    public class Text(
        name: String,
        internal val font: DocumentFont,
        internal val value: String = "",
        internal val size: Float = 11f,
        /** Breaks lines and scrolls. The value given here shows one line per line break. */
        internal val multiline: Boolean = false,
        /** Shows dots. A value cannot be given: it would be readable in the file. */
        internal val password: Boolean = false,
        internal val maxLength: Int? = null,
        description: String? = null,
        required: Boolean = false,
        readOnly: Boolean = false,
    ) : PdfField(name, description, required, readOnly) {
        init {
            positive(size, "size")
            require(
                maxLength == null || maxLength >= value.length && maxLength > 0,
            ) { "The value is longer than maxLength" }
            require(!password || value.isEmpty()) { "A password cannot be stored as a field's value" }
            require(!password || !multiline) { "A password has one line" }
        }
    }

    /** A box to check. */
    public class CheckBox(
        name: String,
        internal val checked: Boolean = false,
        description: String? = null,
        required: Boolean = false,
        readOnly: Boolean = false,
    ) : PdfField(name, description, required, readOnly)

    /**
     * One choice, [option], of the group [name]: place one per option, on any pages. At most one
     * is [selected].
     */
    public class RadioButton(
        name: String,
        internal val option: String,
        internal val selected: Boolean = false,
        description: String? = null,
        required: Boolean = false,
        readOnly: Boolean = false,
    ) : PdfField(name, description, required, readOnly) {
        init {
            require(option.isNotBlank() && option != "Off") { "An option cannot be empty nor 'Off', was '$option'" }
        }
    }

    /** A list to choose from: [dropDown], or open in its rectangle. */
    public class Choice(
        name: String,
        internal val font: DocumentFont,
        options: List<String>,
        internal val selected: Int? = null,
        internal val dropDown: Boolean = true,
        internal val size: Float = 11f,
        description: String? = null,
        required: Boolean = false,
        readOnly: Boolean = false,
    ) : PdfField(name, description, required, readOnly) {
        internal val options: List<String> = options.toList()

        init {
            positive(size, "size")
            require(this.options.isNotEmpty()) { "A choice needs options" }
            require(
                selected == null || selected in this.options.indices,
            ) { "No option $selected of ${this.options.size}" }
        }
    }
}

/** A field on a page: its widget annotation, and the faces it shows, by state. */
internal class Widget(
    val ref: PdfContentRef,
    val field: PdfField,
    val rectangle: PageRectangle,
    val faces: List<Pair<String, PageContent.Form>>,
) {
    val id: Int get() = ref.annotation
}

/** Draws fields as they first show; readers draw them again when they are filled in. */
internal object FieldFaces {
    private const val PADDING = 2f

    fun draw(
        field: PdfField,
        width: Float,
        height: Float,
        face: (PdfCanvas.() -> Unit) -> PageContent.Form,
    ): List<Pair<String, PageContent.Form>> =
        when (field) {
            is PdfField.Text -> {
                val lines = if (field.multiline) field.value.split('\n') else listOf(field.value)
                listOf(
                    "" to
                        face {
                            frame(
                                width,
                                height,
                            ).also { texts(field.font, field.size, lines, height, !field.multiline) }
                        },
                )
            }
            is PdfField.Choice -> {
                val shown =
                    if (field.dropDown) {
                        listOf(
                            field.selected?.let(field.options::get).orEmpty(),
                        )
                    } else {
                        field.options
                    }
                listOf(
                    "" to
                        face {
                            frame(width, height)
                            if (!field.dropDown && field.selected != null) highlight(field, width, height)
                            texts(field.font, field.size, shown, height, field.dropDown)
                        },
                )
            }
            is PdfField.CheckBox ->
                listOf(
                    "Off" to face { frame(width, height) },
                    "Yes" to
                        face {
                            frame(width, height)
                            val tick =
                                PagePath {
                                    moveTo(width * 0.22f, height * 0.5f)
                                    lineTo(width * 0.42f, height * 0.25f)
                                    lineTo(width * 0.8f, height * 0.78f)
                                }
                            stroke(tick, stroke = PageStroke(maxOf(0.1f, minOf(width, height) * 0.1f)))
                        },
                )
            is PdfField.RadioButton -> {
                val ring = circle(width, height, 0.5f)
                val dot = circle(width, height, 0.25f)
                listOf(
                    "Off" to face { stroke(ring, stroke = PageStroke(0.75f)) },
                    "On" to
                        face {
                            stroke(ring, stroke = PageStroke(0.75f))
                            fill(dot)
                        },
                )
            }
        }

    private fun circle(
        width: Float,
        height: Float,
        part: Float,
    ): PagePath {
        val r = maxOf(0f, minOf(width, height) * part - 0.5f)
        return PagePath { ellipse(PageRectangle(width / 2 - r, height / 2 - r, width / 2 + r, height / 2 + r)) }
    }

    private fun PdfCanvas.frame(
        width: Float,
        height: Float,
    ) {
        if (width <= 1f || height <= 1f) return
        val edge = PagePath.rectangle(PageRectangle(0.375f, 0.375f, width - 0.375f, height - 0.375f))
        stroke(edge, PagePaint.gray(0.4f), PageStroke(0.75f))
    }

    private fun PdfCanvas.highlight(
        field: PdfField.Choice,
        width: Float,
        height: Float,
    ) {
        val top = height - PADDING - (field.selected ?: 0) * field.size * LEADING
        val bottom = maxOf(0f, top - field.size * LEADING)
        if (top > bottom && width > 2) {
            fill(PagePath.rectangle(PageRectangle(1f, bottom, width - 1f, top)), PagePaint.rgb(0xB3D4FC))
        }
    }

    private const val LEADING = 1.25f

    private fun PdfCanvas.texts(
        font: DocumentFont,
        size: Float,
        lines: List<String>,
        height: Float,
        centered: Boolean,
    ) {
        var y =
            if (centered) {
                (height - size * (font.ascent + font.descent)) / 2
            } else {
                height - PADDING -
                    size * font.ascent
            }
        for (line in lines) {
            if (line.isNotEmpty()) text(font, size, PADDING, y, line)
            y -= size * LEADING
        }
    }

    /** What a widget says of its field besides its place: type, value, flags. */
    fun entries(
        field: PdfField,
        out: Bytes,
    ) {
        when (field) {
            is PdfField.Text -> {
                var flags = field.commonFlags
                if (field.multiline) flags = flags or (1 shl 12)
                if (field.password) flags = flags or (1 shl 13)
                out
                    .ascii("/FT/Tx/Ff ")
                    .int(flags)
                    .ascii("/V")
                    .text(field.value)
                field.maxLength?.let { out.ascii("/MaxLen ").int(it) }
                appearance(field.size, out)
            }
            is PdfField.Choice -> {
                out.ascii("/FT/Ch/Ff ").int(field.commonFlags or if (field.dropDown) 1 shl 17 else 0).ascii("/Opt[")
                for (o in field.options) out.text(o)
                out.ascii("]")
                field.selected?.let {
                    out
                        .ascii("/V")
                        .text(field.options[it])
                        .ascii("/I[")
                        .int(it)
                        .ascii("]")
                }
                appearance(field.size, out)
            }
            is PdfField.CheckBox -> {
                val state = if (field.checked) "/Yes" else "/Off"
                out
                    .ascii("/FT/Btn/Ff ")
                    .int(field.commonFlags)
                    .ascii("/V")
                    .ascii(state)
                    .ascii("/AS")
                    .ascii(state)
            }
            // The group has the value
            is PdfField.RadioButton -> Unit
        }
    }

    /** What readers write with once the field is filled in: a font they all have, not the subset one. */
    private fun appearance(
        size: Float,
        out: Bytes,
    ) {
        out.ascii("/DA(/Helv ").number(size).ascii(" Tf 0 g)")
    }
}
