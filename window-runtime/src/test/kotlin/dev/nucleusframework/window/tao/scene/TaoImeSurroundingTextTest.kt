@file:OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)

package dev.nucleusframework.window.tao.scene

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the input method reads around the caret, and what it deletes there (#1133). */
class TaoImeSurroundingTextTest {
    private fun surrounding(
        text: String,
        selection: TextRange = TextRange(text.length),
        composition: TextRange? = null,
        masked: Boolean = false,
    ) = imeSurroundingText(TextFieldValue(text, selection, composition), masked)

    @Test
    fun `the text is reported with the caret`() {
        assertEquals(TaoImeSurroundingText("hello", 2), surrounding("hello", TextRange(2)))
        assertEquals(TaoImeSurroundingText.Empty, surrounding(""))
    }

    @Test
    fun `the composition is left out`() {
        assertEquals(TaoImeSurroundingText("abef", 2), surrounding("abCDef", TextRange(4), TextRange(2, 4)))
        // The caret may stand anywhere in the composition.
        assertEquals(TaoImeSurroundingText("abef", 2), surrounding("abCDef", TextRange(3), TextRange(2, 4)))
    }

    @Test
    fun `the caret of a selection is its end, whichever way it was made`() {
        assertEquals(5, surrounding("hello", TextRange(0, 5)).cursor)
        assertEquals(5, surrounding("hello", TextRange(5, 0)).cursor)
    }

    @Test
    fun `a password is only counted`() {
        assertEquals(TaoImeSurroundingText("•••", 2), surrounding("a😀b", TextRange(3), masked = true))
    }

    @Test
    fun `a long text is cut around the caret, never inside a character`() {
        val text = "😀".repeat(2_000)
        for (caret in listOf(0, 2, 1_998, 2_000, text.length)) {
            val result = surrounding(text, TextRange(caret))
            assertTrue(result.text.encodeToByteArray().size < 4_000, "fits a Wayland message")
            assertEquals(text.take(result.text.length), result.text, "whole characters only")
            assertEquals(0, result.cursor % 2)
        }
        val odd = "a" + "😀".repeat(1_000)
        val result = surrounding(odd, TextRange(1_001))
        assertTrue(!result.text.first().isLowSurrogate() && !result.text.last().isHighSurrogate())
    }

    @Test
    fun `deleting before the caret takes whole characters`() =
        forEachFieldKind("ab😀") {
            deleteSurrounding(1, 0)
            assertEquals("ab", text())
            deleteSurrounding(1, 0)
            assertEquals("a", text())
        }

    @Test
    fun `a caret inside a surrogate pair deletes from the start of the pair`() =
        forEachFieldKind("a😀b") {
            select(TextRange(2))
            deleteSurrounding(1, 0)
            assertEquals("😀b", text())
        }

    @Test
    fun `deleting on both sides`() =
        forEachFieldKind("abcdef") {
            select(TextRange(3))
            deleteSurrounding(2, 1)
            assertEquals("aef", text())
        }

    @Test
    fun `deleting more than there is stops at the ends`() =
        forEachFieldKind("abc") {
            deleteSurrounding(50, 50)
            assertEquals("", text())
            deleteSurrounding(1, 0)
            assertEquals("", text())
        }

    @Test
    fun `deleting with a selection deletes the selection`() =
        forEachFieldKind("hello world") {
            select(TextRange(0, 5))
            deleteSurrounding(1, 0)
            assertEquals(" world", text())
        }

    @Test
    fun `deleting while composing removes text before the composition`() =
        forEachFieldKind("abc") {
            preedit("にほ")
            deleteSurrounding(1, 0)
            assertEquals("ab", text())
            preedit("にほん")
            assertEquals("abにほん", text())
            commit("日本")
            assertEquals("ab日本", text())
        }

    private class Field(
        val text: () -> String,
        val select: (TextRange) -> Unit,
        val deleteSurrounding: (Int, Int) -> Unit,
        val preedit: (String) -> Unit,
        val commit: (String) -> Unit,
    )

    /** Compose has two text field implementations, with two editing scopes. */
    private fun forEachFieldKind(
        initial: String,
        block: Field.() -> Unit,
    ) {
        runTaoSceneTest {
            var value by mutableStateOf(TextFieldValue(initial))
            setContent { BasicTextField(value, { value = it }, Modifier.size(200.dp, 60.dp)) }
            click(100f, 30f)
            frameUntilIdle()
            val field =
                Field({ value.text }, {
                    value = value.copy(selection = it)
                    frameUntilIdle()
                }, ::imeDeleteSurrounding, ::imePreedit, ::imeCommit)
            field.select(TextRange(initial.length))
            field.block()
        }
        runTaoSceneTest {
            val state = TextFieldState(initial)
            setContent { BasicTextField(state, Modifier.size(200.dp, 60.dp)) }
            click(100f, 30f)
            frameUntilIdle()
            val field =
                Field({ state.text.toString() }, {
                    state.edit { selection = it }
                    frameUntilIdle()
                }, ::imeDeleteSurrounding, ::imePreedit, ::imeCommit)
            field.select(TextRange(initial.length))
            field.block()
        }
    }
}
