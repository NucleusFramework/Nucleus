package dev.nucleusframework.window.tao.event

import androidx.compose.foundation.gestures.NucleusWheelEvent
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.scene.ComposeScene
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.internal.nojavadesktop.NoJavaDesktopHooks
import dev.nucleusframework.window.tao.TaoPointerScrollEvent
import java.awt.Component
import java.awt.event.InputEvent
import java.awt.event.MouseWheelEvent
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The wheel metadata Compose's scroll config reads (`scrollAmount`, scroll by
 * page, precise rotation), carried without AWT.
 *
 * `MouseEvent`'s static initialiser calls `Toolkit.getDefaultToolkit()`, so the
 * first AWT [MouseWheelEvent] built started the whole AWT toolkit (`XToolkit`,
 * an X11 connection under Wayland, the `AWT-XAWT` thread) in an app that has no
 * AWT window. The Gradle plugin's `AwtToolkitFreeTransform` generates
 * [NucleusWheelEvent] into `foundation-desktop` and teaches its three wheel
 * readers to accept it; without the patch (IDE run, tests, no plugin) the class
 * is missing and [create] returns `null`, and the caller falls back to
 * [TaoSyntheticMouseWheelEvent].
 */
internal object TaoWheelEventCarrier {
    @Volatile
    private var available = true

    fun create(event: TaoPointerScrollEvent): Any? {
        if (!available) return null
        val precise = event.primaryAxisDelta.toDouble()
        return try {
            NucleusWheelEvent(
                event.scrollAmount.coerceAtLeast(1),
                false,
                isPreciseWheelRotation(precise),
            )
        } catch (_: LinkageError) {
            available = false
            null
        }
    }

    /**
     * Foundation's `MouseWheelEvent.isPreciseWheelRotation` for the event
     * [TaoSyntheticMouseWheelEvent] would build (`wheelRotation` = the rounded
     * precise rotation): never on Windows, else a fractional delta.
     */
    private fun isPreciseWheelRotation(precise: Double): Boolean =
        Platform.Current != Platform.Windows && abs(precise - precise.roundToInt()) > PRECISE_ROTATION_EPSILON

    private const val PRECISE_ROTATION_EPSILON = 0.001
}

internal val TaoPointerScrollEvent.primaryAxisDelta: Float
    get() = if (abs(dxAwt) >= abs(dyAwt)) dxAwt else dyAwt

internal object TaoSyntheticMouseWheelEvent {
    // Bare Component, never a Swing component: this `val` initialises on the first
    // scroll ON THE TAO MAIN THREAD (GTK/GLX loop). A `JPanel` would run the Swing
    // L&F / toolkit init there and deadlock the app. See [TaoSyntheticKey].
    private val source: Component = object : Component() {}

    fun create(
        event: TaoPointerScrollEvent,
        x: Float,
        y: Float,
        keyboardModifiers: PointerKeyboardModifiers,
    ): MouseWheelEvent {
        val preciseWheelRotation = event.primaryAxisDelta.toDouble()
        return MouseWheelEvent(
            source,
            MouseWheelEvent.MOUSE_WHEEL,
            System.currentTimeMillis(),
            keyboardModifiers.toAwtModifiersEx(),
            x.roundToInt(),
            y.roundToInt(),
            0,
            0,
            0,
            false,
            MouseWheelEvent.WHEEL_UNIT_SCROLL,
            event.scrollAmount.coerceAtLeast(1),
            preciseWheelRotation.roundToInt(),
            preciseWheelRotation,
        )
    }

    private fun PointerKeyboardModifiers.toAwtModifiersEx(): Int =
        (if (isShiftPressed) InputEvent.SHIFT_DOWN_MASK else 0) or
            (if (isCtrlPressed) InputEvent.CTRL_DOWN_MASK else 0) or
            (if (isAltPressed) InputEvent.ALT_DOWN_MASK else 0) or
            (if (isMetaPressed) InputEvent.META_DOWN_MASK else 0)
}

/**
 * Feeds one step of a trackpad pan into the scene as Compose's `PanStart` /
 * `PanMove` / `PanEnd` (#654). [panOffset] is in pixels with Compose's sign
 * (positive = content scrolls down / right, like `scrollDelta`); foundation's
 * `TrackpadScrollingLogic` consumes it directly, so unlike wheel scrolls no
 * AWT-shaped native event is attached — `ScrollConfig` is only consulted for
 * `Scroll` events.
 */
@OptIn(InternalComposeUiApi::class)
internal fun ComposeScene.dispatchTrackpadPan(
    x: Float,
    y: Float,
    type: PointerEventType,
    panOffset: Offset,
    keyboardModifiers: PointerKeyboardModifiers = PointerKeyboardModifiers(),
) {
    sendPointerEvent(
        eventType = type,
        position = Offset(x, y),
        type = PointerType.Mouse,
        keyboardModifiers = keyboardModifiers,
        panGestureOffset = panOffset,
    )
}

/**
 * Feeds an already AWT-shaped [TaoPointerScrollEvent] into the scene, with the
 * wheel metadata Compose Desktop's scroll config reads for `scrollAmount` /
 * `preciseWheelRotation`: a [TaoWheelEventCarrier], or a synthetic AWT
 * `MouseWheelEvent` when the plugin patch is absent.
 *
 * Single Compose entry for wheel input: [dev.nucleusframework.window.tao.TaoWindow]
 * produces the event; popup WndProcs / NSPanel / X11 Button4–7 skip tao and
 * must map first ([win32WheelToAwtScrollEvent], [appKitWheelToAwtScrollEvent],
 * [linuxWheelToAwtScrollEvent]).
 */
@OptIn(InternalComposeUiApi::class)
internal fun ComposeScene.dispatchAwtShapedScroll(
    x: Float,
    y: Float,
    event: TaoPointerScrollEvent,
    keyboardModifiers: PointerKeyboardModifiers = PointerKeyboardModifiers(),
) {
    sendPointerEvent(
        eventType = PointerEventType.Scroll,
        position = Offset(x, y),
        scrollDelta = Offset(event.dxAwt, event.dyAwt),
        type = PointerType.Mouse,
        keyboardModifiers = keyboardModifiers,
        nativeEvent =
            TaoWheelEventCarrier.create(event)
                ?: if (NoJavaDesktopHooks.isAbsent) {
                    null
                } else {
                    TaoSyntheticMouseWheelEvent.create(
                        event = event,
                        x = x,
                        y = y,
                        keyboardModifiers = keyboardModifiers,
                    )
                },
    )
}
