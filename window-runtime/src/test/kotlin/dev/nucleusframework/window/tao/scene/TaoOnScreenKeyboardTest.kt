package dev.nucleusframework.window.tao.scene

import kotlin.test.Test
import kotlin.test.assertEquals

/** When a session or a request brings the on-screen keyboard up (#1133). */
class TaoOnScreenKeyboardTest {
    private var now = 0L
    private var shown = 0
    private val keyboard = TaoOnScreenKeyboard(nanoTime = { now }) { shown++ }

    private fun advanceMillis(millis: Long) {
        now += millis * 1_000_000
    }

    @Test
    fun `a session that follows a tap shows the keyboard`() {
        keyboard.onPointerActivity()
        advanceMillis(50)
        keyboard.onSessionStarted()
        assertEquals(1, shown)
    }

    @Test
    fun `a session no tap started leaves the keyboard down`() {
        keyboard.onSessionStarted()
        assertEquals(0, shown)
    }

    @Test
    fun `a session long after the last tap leaves the keyboard down`() {
        keyboard.onPointerActivity()
        advanceMillis(600)
        keyboard.onSessionStarted()
        assertEquals(0, shown)
    }

    @Test
    fun `one tap shows the keyboard for one session only`() {
        keyboard.onPointerActivity()
        keyboard.onSessionStarted()
        keyboard.onSessionEnded()
        keyboard.onSessionStarted()
        assertEquals(1, shown)
    }

    @Test
    fun `a request during a session shows the keyboard at once, every time`() {
        keyboard.onSessionStarted()
        keyboard.show()
        keyboard.show()
        assertEquals(2, shown)
    }

    @Test
    fun `a request just before the session waits for it`() {
        keyboard.show()
        assertEquals(0, shown)
        keyboard.onSessionStarted()
        assertEquals(1, shown)
    }
}
