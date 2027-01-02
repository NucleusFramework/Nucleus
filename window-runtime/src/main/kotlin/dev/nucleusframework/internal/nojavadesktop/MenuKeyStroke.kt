package dev.nucleusframework.internal.nojavadesktop

/**
 * What the plugin's `NoJavaDesktopTransform` puts in place of `javax.swing.KeyStroke` in Jewel's
 * menus: a key with its modifiers, as AWT codes, that equals another of the same key. Only the
 * members Jewel calls. Not an API, as the rest of this package.
 */
public data class MenuKeyStroke(
    public val keyCode: Int,
    public val modifiers: Int,
    private val isOnKeyRelease: Boolean,
) {
    /** A stroke of a key has no character, as Swing's `KeyEvent.CHAR_UNDEFINED`. */
    public val keyChar: Char get() = Char.MAX_VALUE

    /** Swing's static factories. */
    public companion object {
        /** Swing's `KeyStroke.getKeyStroke(keyCode, modifiers)`. */
        @JvmStatic
        public fun getKeyStroke(
            keyCode: Int,
            modifiers: Int,
        ): MenuKeyStroke = MenuKeyStroke(keyCode, modifiers, isOnKeyRelease = false)

        /** Swing's `KeyStroke.getKeyStroke(keyCode, modifiers, onKeyRelease)`. */
        @JvmStatic
        public fun getKeyStroke(
            keyCode: Int,
            modifiers: Int,
            onKeyRelease: Boolean,
        ): MenuKeyStroke = MenuKeyStroke(keyCode, modifiers, onKeyRelease)
    }
}
