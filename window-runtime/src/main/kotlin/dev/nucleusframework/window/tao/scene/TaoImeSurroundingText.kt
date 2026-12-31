package dev.nucleusframework.window.tao.scene

import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue

/** The text an input method sees around the caret; [cursor] is a UTF-16 offset in [text]. */
internal data class TaoImeSurroundingText(
    val text: String,
    val cursor: Int,
) {
    internal companion object {
        val Empty = TaoImeSurroundingText("", 0)
    }
}

/**
 * UTF-16 units sent on each side of the caret. A Wayland message holds 4000
 * bytes, and a unit takes at most 3 in UTF-8.
 */
private const val WINDOW_UTF16 = 500

private const val PASSWORD_MASK = "\u2022"

/** Whether a field of this type hides its text, so the input method must not see it either. */
internal fun KeyboardType.hidesText(): Boolean = this == KeyboardType.Password || this == KeyboardType.NumberPassword

/**
 * The text around the caret of a field holding [value], as text-input-v3 wants
 * it: without the composition, which the input method knows already. GTK 3 has
 * no way to report a selection, so the caret stands at its end: at the start,
 * GNOME's keyboard would find nothing before the caret to delete.
 *
 * With [masked], every character is a bullet, as GTK's own password entry
 * reports: the input method can count and delete, not read.
 */
internal fun imeSurroundingText(
    value: TextFieldValue,
    masked: Boolean,
): TaoImeSurroundingText {
    val text = value.text
    val caret = value.selection.max.coerceIn(0, text.length)
    val beforeEnd = value.composition?.min?.coerceIn(0, text.length) ?: caret
    val afterStart = value.composition?.max?.coerceIn(beforeEnd, text.length) ?: caret
    var start = (beforeEnd - WINDOW_UTF16).coerceAtLeast(0)
    var end = (afterStart + WINDOW_UTF16).coerceAtMost(text.length)
    // Never start or end on half a surrogate pair.
    if (start in 1 until beforeEnd && text[start].isLowSurrogate()) start++
    if (end in afterStart + 1 until text.length && text[end].isLowSurrogate()) end--
    val before = text.substring(start, beforeEnd).let { if (masked) it.masked() else it }
    val after = text.substring(afterStart, end).let { if (masked) it.masked() else it }
    return TaoImeSurroundingText(before + after, before.length)
}

private fun String.masked(): String = PASSWORD_MASK.repeat(codePointCount(0, length))
