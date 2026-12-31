package dev.nucleusframework.window.tao.scene

/**
 * When to ask the compositor for its on-screen keyboard (#1133).
 *
 * Compose says so itself for a tap in a field that has the focus already, and
 * so can the app, through `SoftwareKeyboardController.show()`. A tap that
 * *gives* the focus only starts an input session, like the focus an app moves
 * on its own, a window activated again or a session Compose restarts, and those
 * must not bring back a keyboard the user has closed. So a new session shows it
 * only when it follows a tap or a click.
 */
internal class TaoOnScreenKeyboard(
    private val nanoTime: () -> Long = System::nanoTime,
    private val showNow: () -> Unit,
) {
    private var sessionActive = false
    private var wantedSince: Long? = null

    /**
     * A finger was lifted, or the primary button pressed or released: where
     * Compose gives a field the focus. Call before Compose sees the event.
     */
    fun onPointerActivity() {
        wantedSince = nanoTime()
    }

    /**
     * Compose or the app asks for the keyboard. Without a session yet, the next
     * one shows it, if it starts within 500 ms.
     */
    fun show() {
        if (sessionActive) showNow() else wantedSince = nanoTime()
    }

    fun onSessionStarted() {
        sessionActive = true
        val since = wantedSince ?: return
        wantedSince = null
        if (nanoTime() - since <= SESSION_FOLLOWS_WITHIN_NANOS) showNow()
    }

    fun onSessionEnded() {
        sessionActive = false
    }

    private companion object {
        const val SESSION_FOLLOWS_WITHIN_NANOS = 500_000_000L
    }
}
