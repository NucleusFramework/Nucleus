package dev.nucleusframework.internal.nojavadesktop

import androidx.compose.ui.input.pointer.PointerIcon
import dev.nucleusframework.window.tao.TaoCursorIcon
import dev.nucleusframework.window.tao.TaoPointerIcon
import dev.nucleusframework.window.tao.dnd.TaoDropTransferable
import dev.nucleusframework.window.tao.dnd.TaoInboundDragEvent
import dev.nucleusframework.window.tao.event.TaoKeyEventCarrier
import org.jetbrains.skia.Data
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontMgr
import java.awt.datatransfer.Transferable

/**
 * Static entry points that the plugin's `NoJavaDesktopTransform` writes into Compose and Jewel
 * bytecode, so that a Tao app runs on a runtime image without the `java.desktop` module
 * (`nucleusOptimization { noJavaDesktop = true }`). Not an API: the package is excluded from the
 * ABI dump and every member may change with the transform. With `java.desktop` present, every hook
 * behaves as the code it replaced. See `docs/internals/no-java-desktop.md`.
 */
@Suppress("TooManyFunctions") // one entry point per transform rule
public object NoJavaDesktopHooks {
    /**
     * `true` when the boot layer has no `java.desktop` module (computed once), or when the native
     * image was built with `-Dnucleus.noJavaDesktop=true`: the plugin then initializes this object
     * at build time, so the field is a constant and native-image drops every AWT branch it guards.
     */
    @JvmField
    public val isAbsent: Boolean =
        System.getProperty(NO_JAVA_DESKTOP_PROPERTY).toBoolean() ||
            ModuleLayer.boot().findModule("java.desktop").isEmpty

    /**
     * Compose's `isRtl(Locale)` without `java.awt.ComponentOrientation`: the languages that class
     * lays out right to left.
     */
    @JvmStatic
    public fun isRtl(locale: java.util.Locale): Boolean = locale.language in RTL_LANGUAGES

    private val RTL_LANGUAGES = setOf("ar", "fa", "he", "iw", "ji", "ur", "yi")

    /** Compose's `DesktopUriHandler.openUri` without `java.awt.Desktop`: Tao's own handler. */
    @JvmStatic
    public fun openUri(uri: String) {
        dev.nucleusframework.window.tao.TaoUriHandler
            .openUri(uri)
    }

    /**
     * What FileKit's pickers get in place of their AWT window converter (JNA's
     * `Native.getWindowID`): without `java.desktop` no dialog parent is an AWT window.
     */
    @JvmStatic
    public fun noAwtWindowResolver(): (Any?) -> Long? = NoAwtWindowResolver

    private object NoAwtWindowResolver : (Any?) -> Long? {
        override fun invoke(window: Any?): Long? = null
    }

    /** Set by the plugin on `native-image` for `nucleusOptimization { noJavaDesktop }`. */
    public const val NO_JAVA_DESKTOP_PROPERTY: String = "nucleus.noJavaDesktop"

    /**
     * Guard prepended to Compose's `awtEventOrNull` accessors: their `instanceof
     * java.awt.event.*` would throw `NoClassDefFoundError` on any non-null native event.
     */
    @JvmStatic
    public fun absent(): Boolean = isAbsent

    /**
     * Foundation's `isTypedEvent` for the AWT-free key carrier: `1` when [nativeEvent] is a
     * printable KEY_TYPED [TaoKeyEventCarrier], `0` for another carrier, `-1` when it is no carrier
     * (the original AWT code then runs).
     */
    @JvmStatic
    public fun typedEventState(nativeEvent: Any?): Int {
        if (nativeEvent !is TaoKeyEventCarrier) return -1
        return if (nativeEvent.id == TaoKeyEventCarrier.KEY_TYPED && isPrintable(nativeEvent.keyChar)) 1 else 0
    }

    // Foundation's TextFieldKeyInput_desktopKt.isPrintable, verbatim.
    private fun isPrintable(c: Char): Boolean {
        val block = Character.UnicodeBlock.of(c)
        return !Character.isISOControl(c) && c != '￿' && block != null && block != Character.UnicodeBlock.SPECIALS
    }

    /**
     * An AWT cursor type as a pointer icon: the `PointerIcon.Default` / `Crosshair` / `Text` /
     * `Hand` singletons, built in `PointerIcon_desktopKt.<clinit>`, and the resize cursors of
     * Jewel's `SplitLayout`.
     */
    @JvmStatic
    public fun pointerIcon(awtCursorType: Int): PointerIcon =
        if (isAbsent) {
            TaoPointerIcon(
                when (awtCursorType) {
                    AWT_CROSSHAIR_CURSOR -> TaoCursorIcon.CROSSHAIR
                    AWT_TEXT_CURSOR -> TaoCursorIcon.TEXT
                    AWT_HAND_CURSOR -> TaoCursorIcon.HAND
                    AWT_WAIT_CURSOR -> TaoCursorIcon.WAIT
                    AWT_MOVE_CURSOR -> TaoCursorIcon.MOVE
                    AWT_E_RESIZE_CURSOR, AWT_W_RESIZE_CURSOR -> TaoCursorIcon.EW_RESIZE
                    AWT_N_RESIZE_CURSOR, AWT_S_RESIZE_CURSOR -> TaoCursorIcon.NS_RESIZE
                    AWT_NE_RESIZE_CURSOR, AWT_SW_RESIZE_CURSOR -> TaoCursorIcon.NESW_RESIZE
                    AWT_NW_RESIZE_CURSOR, AWT_SE_RESIZE_CURSOR -> TaoCursorIcon.NWSE_RESIZE
                    else -> TaoCursorIcon.DEFAULT
                },
            )
        } else {
            AwtCalls.of(awtCursorType)
        }

    /**
     * Jewel's `computeInterLineHeightPx` without AWT: `java.awt.FontMetrics.getHeight()` of the
     * font resource at [fontSize] px, as Skia measures it. Same rounding as AWT's
     * `FontDesignMetrics` (ascent and descent + leading each rounded up from 0.05 below), which
     * gives the same integer for Inter at every size from 6 to 40 px. Line heights are a pure
     * function of the size, so results are cached.
     */
    @JvmStatic
    public fun lineHeightPx(
        anchor: Class<*>,
        resource: String,
        fontSize: Float,
    ): Int =
        lineHeights.getOrPut("$resource@$fontSize") {
            val bytes =
                checkNotNull(anchor.classLoader.getResourceAsStream(resource)) { "Missing font $resource" }
                    .use { it.readAllBytes() }
            // Closed at once: only the integer is kept, never the font's native copy.
            Data.makeFromBytes(bytes).use { data ->
                checkNotNull(FontMgr.default.makeFromData(data)) { "Bad font $resource" }.use { typeface ->
                    Font(typeface, fontSize).use { font ->
                        val metrics = font.metrics
                        (ROUNDING_UP - metrics.ascent).toInt() +
                            (ROUNDING_UP + metrics.descent + metrics.leading).toInt()
                    }
                }
            }
        }

    private val lineHeights = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** `java.awt.GraphicsEnvironment.isHeadless()`; `false` without java.desktop (a Tao app has a display). */
    @JvmStatic
    public fun isHeadless(): Boolean = !isAbsent && AwtCalls.isHeadless()

    /**
     * `java.awt.Toolkit.getDefaultToolkit().getScreenResolution()`, which Compose resources read
     * outside a composition (`getString(Res.string...)`). Without java.desktop: what they take
     * themselves when AWT is headless, 160 (`mdpi`). Only density-qualified drawables depend on it.
     */
    @JvmStatic
    public fun screenResolution(): Int = if (isAbsent) MDPI else AwtCalls.screenResolution()

    /**
     * `java.awt.event.KeyEvent.getKeyText(keyCode)` (Compose's `Key.toString()`). Without
     * java.desktop: the English names AWT uses for the common keys, else AWT's own
     * "Unknown keyCode: 0x…" form.
     */
    @JvmStatic
    @Suppress("MagicNumber") // AWT's VK_* codes
    public fun keyText(keyCode: Int): String =
        if (!isAbsent) {
            AwtCalls.keyText(keyCode)
        } else {
            when (keyCode) {
                in 0x30..0x39, in 0x41..0x5A -> keyCode.toChar().toString()
                in 0x70..0x7B -> "F${keyCode - 0x6F}"
                else -> KEY_TEXTS[keyCode] ?: "Unknown keyCode: 0x${Integer.toHexString(keyCode)}"
            }
        }

    @Suppress("MagicNumber") // AWT's VK_* codes
    private val KEY_TEXTS =
        mapOf(
            0x0A to "Enter",
            0x08 to "Backspace",
            0x09 to "Tab",
            0x1B to "Escape",
            0x20 to "Space",
            0x10 to "Shift",
            0x11 to "Ctrl",
            0x12 to "Alt",
            0x9D to "Meta",
            0x14 to "Caps Lock",
            0x25 to "Left",
            0x26 to "Up",
            0x27 to "Right",
            0x28 to "Down",
            0x21 to "Page Up",
            0x22 to "Page Down",
            0x23 to "End",
            0x24 to "Home",
            0x7F to "Delete",
            0x9B to "Insert",
        )

    /**
     * Replaces Compose's `DragAndDropEvent.awtTransferable` body when java.desktop is absent: the
     * inbound drag's native event is then a plain [TaoInboundDragEvent], not a `java.awt.dnd` event.
     */
    @JvmStatic
    public fun dropTransferable(nativeEvent: Any?): Transferable =
        (nativeEvent as? TaoInboundDragEvent)?.let { TaoDropTransferable(it.payload) }
            ?: throw IllegalStateException("Not a Tao drag and drop event: $nativeEvent")

    /**
     * Jewel's context-menu shortcut hint without a Swing `KeyStroke`: "⌘C" on macOS, "Ctrl+C"
     * elsewhere (what AWT's `KeyEvent.getModifiersExText` + `getKeyText` give), for the four
     * actions Jewel's standalone provider maps; "" for anything else.
     */
    @JvmStatic
    public fun jewelShortcutHint(
        action: Any?,
        copy: Class<*>,
        paste: Class<*>,
        cut: Class<*>,
        selectAll: Class<*>,
    ): String {
        val key =
            when {
                copy.isInstance(action) -> "C"
                paste.isInstance(action) -> "V"
                cut.isInstance(action) -> "X"
                selectAll.isInstance(action) -> "A"
                else -> return ""
            }
        return if (System.getProperty("os.name").orEmpty().startsWith("Mac")) "\u2318$key" else "Ctrl+$key"
    }

    // AWT's 0.95, minus the float error between its metrics and Skia's: a descent of 4.05 (JetBrains
    // Mono at 13.5 px) plus 0.95 lands just under 5 there and on 5 here.
    private const val ROUNDING_UP = 0.9498f
    private const val AWT_CROSSHAIR_CURSOR = 1
    private const val AWT_TEXT_CURSOR = 2
    private const val AWT_WAIT_CURSOR = 3
    private const val AWT_SW_RESIZE_CURSOR = 4
    private const val AWT_SE_RESIZE_CURSOR = 5
    private const val AWT_NW_RESIZE_CURSOR = 6
    private const val AWT_NE_RESIZE_CURSOR = 7
    private const val AWT_N_RESIZE_CURSOR = 8
    private const val AWT_S_RESIZE_CURSOR = 9
    private const val AWT_W_RESIZE_CURSOR = 10
    private const val AWT_E_RESIZE_CURSOR = 11
    private const val AWT_HAND_CURSOR = 12
    private const val AWT_MOVE_CURSOR = 13
    private const val MDPI = 160
}

/** Kept apart so that [NoJavaDesktopHooks] never links an AWT class when java.desktop is absent. */
private object AwtCalls {
    fun of(type: Int): PointerIcon = PointerIcon(java.awt.Cursor(type))

    fun isHeadless(): Boolean = java.awt.GraphicsEnvironment.isHeadless()

    fun screenResolution(): Int =
        java.awt.Toolkit
            .getDefaultToolkit()
            .screenResolution

    fun keyText(keyCode: Int): String =
        java.awt.event.KeyEvent
            .getKeyText(keyCode)
}
