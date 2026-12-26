package dev.nucleusframework.window.tao.event

import androidx.compose.ui.awt.awtEventOrNull
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import dev.nucleusframework.window.tao.TaoKeyLocation
import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Compose key and nested AWT event [taoKeyEvent] builds from an AWT key code and location. */
class TaoSyntheticKeyTest {
    @Test
    fun `X11 keypad arrows become Compose's keypad arrows`() {
        for ((vkCode, expected) in x11KeypadArrows) {
            assertEquals(expected, press(vkCode, TaoKeyLocation.NUMPAD).key, "press $vkCode")
            assertEquals(expected, release(vkCode, TaoKeyLocation.NUMPAD).key, "release $vkCode")
        }
    }

    @Test
    fun `X11 keypad arrows keep their code in the nested AWT event`() {
        for (vkCode in x11KeypadArrows.keys) {
            for (event in listOf(press(vkCode, TaoKeyLocation.NUMPAD), release(vkCode, TaoKeyLocation.NUMPAD))) {
                val awtEvent = event.awtEventOrNull
                assertEquals(vkCode, awtEvent?.keyCode)
                assertEquals(KeyEvent.KEY_LOCATION_NUMPAD, awtEvent?.keyLocation)
            }
        }
        assertEquals(KeyEventType.KeyDown, press(KeyEvent.VK_KP_LEFT, TaoKeyLocation.NUMPAD).type)
        assertEquals(KeyEventType.KeyUp, release(KeyEvent.VK_KP_LEFT, TaoKeyLocation.NUMPAD).type)
    }

    @Test
    fun `main and Win32 keypad arrows are unchanged`() {
        val arrows =
            listOf(
                Triple(KeyEvent.VK_UP, Key.DirectionUp, Key.NumPadDirectionUp),
                Triple(KeyEvent.VK_DOWN, Key.DirectionDown, Key.NumPadDirectionDown),
                Triple(KeyEvent.VK_LEFT, Key.DirectionLeft, Key.NumPadDirectionLeft),
                Triple(KeyEvent.VK_RIGHT, Key.DirectionRight, Key.NumPadDirectionRight),
            )
        for ((vkCode, main, keypad) in arrows) {
            assertEquals(main, press(vkCode, TaoKeyLocation.STANDARD).key)
            assertEquals(main, release(vkCode, TaoKeyLocation.STANDARD).key)
            assertEquals(keypad, press(vkCode, TaoKeyLocation.NUMPAD).key)
            assertEquals(keypad, release(vkCode, TaoKeyLocation.NUMPAD).key)
        }
    }

    @Test
    fun `the other keypad keys are unchanged`() {
        val keys =
            mapOf(
                KeyEvent.VK_NUMPAD0 to Key.NumPad0,
                KeyEvent.VK_NUMPAD2 to Key.NumPad2,
                KeyEvent.VK_NUMPAD4 to Key.NumPad4,
                KeyEvent.VK_NUMPAD6 to Key.NumPad6,
                KeyEvent.VK_NUMPAD8 to Key.NumPad8,
                KeyEvent.VK_HOME to Key.NumPadMoveHome,
                KeyEvent.VK_END to Key.NumPadMoveEnd,
                KeyEvent.VK_PAGE_UP to Key.NumPadPageUp,
                KeyEvent.VK_PAGE_DOWN to Key.NumPadPageDown,
                KeyEvent.VK_INSERT to Key.NumPadInsert,
                KeyEvent.VK_DELETE to Key.NumPadDelete,
                KeyEvent.VK_BEGIN to Key(KeyEvent.VK_BEGIN, KeyEvent.KEY_LOCATION_NUMPAD),
            )
        for ((vkCode, expected) in keys) {
            assertEquals(expected, press(vkCode, TaoKeyLocation.NUMPAD).key, "press $vkCode")
            assertEquals(expected, release(vkCode, TaoKeyLocation.NUMPAD).key, "release $vkCode")
        }
    }

    private val x11KeypadArrows =
        mapOf(
            KeyEvent.VK_KP_UP to Key.NumPadDirectionUp,
            KeyEvent.VK_KP_DOWN to Key.NumPadDirectionDown,
            KeyEvent.VK_KP_LEFT to Key.NumPadDirectionLeft,
            KeyEvent.VK_KP_RIGHT to Key.NumPadDirectionRight,
        )

    private fun press(
        vkCode: Int,
        keyLocation: Int,
    ) = keyEvent(keyDown = true, vkCode, keyLocation)

    private fun release(
        vkCode: Int,
        keyLocation: Int,
    ) = keyEvent(keyDown = false, vkCode, keyLocation)

    private fun keyEvent(
        keyDown: Boolean,
        vkCode: Int,
        keyLocation: Int,
    ) = taoKeyEvent(
        keyDown = keyDown,
        vkCode = vkCode,
        keyLocation = keyLocation,
        isShift = false,
        isCtrl = false,
        isAlt = false,
        isMeta = false,
        codePoint = 0,
    )
}
