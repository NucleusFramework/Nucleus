package dev.nucleusframework.window.tao.dnd

import androidx.compose.ui.geometry.Offset
import dev.nucleusframework.core.runtime.ExecutableRuntime
import dev.nucleusframework.window.tao.TaoDragAndDropPayload

/**
 * What every inbound drag-and-drop event of the Tao backend carries, whichever
 * class `DragAndDropEvent.nativeEvent` is: the synthetic AWT events
 * ([TaoSyntheticDragEvent] / [TaoSyntheticDropEvent]) or [TaoPlainDragEvent].
 *
 * Code that reads an inbound event checks for this interface, never for the
 * AWT classes: an `is` against a class of `java.desktop` throws
 * `NoClassDefFoundError` on a runtime that does not have that module.
 */
internal interface TaoInboundDragEvent {
    val payload: TaoDragAndDropPayload

    /** Pointer position in the window's content, in physical pixels. */
    val xPx: Int
    val yPx: Int
}

/**
 * The inbound event where AWT's drop events cannot be built, see
 * [TaoInboundDragEvents.awtBacked]. It depends on nothing outside `java.base`.
 */
internal class TaoPlainDragEvent(
    override val payload: TaoDragAndDropPayload,
    override val xPx: Int,
    override val yPx: Int,
    /** `true` for the drop itself, `false` for enter / over / leave. */
    val isDrop: Boolean,
) : TaoInboundDragEvent {
    override fun toString(): String = "TaoPlainDragEvent(x=$xPx, y=$yPx, drop=$isDrop)"
}

/**
 * Builds the `nativeEvent` of the inbound `DragAndDropEvent`s.
 *
 * Compose's `event.awtTransferable` only recognises AWT's `DropTargetDragEvent`
 * / `DropTargetDropEvent`, and those need a `java.awt.dnd.DropTarget`, whose
 * constructors throw `HeadlessException` when AWT is headless. So the synthetic
 * AWT events are built wherever they can be, which keeps `awtTransferable`
 * working (#912), and a [TaoPlainDragEvent] everywhere else:
 *
 * - AWT is headless: `-Djava.awt.headless=true`, or Linux with no `DISPLAY`
 *   (a Wayland session without XWayland), where the JDK decides so by itself;
 * - the runtime has no `java.desktop` module, where the AWT classes do not
 *   even load. This only keeps the drag path free of the module: stock Compose
 *   needs `java.desktop` to set a scene up, so no whole app runs without it.
 *
 * There the application reads the drag through
 * [dev.nucleusframework.window.tao.taoPayload]; `awtTransferable` cannot be
 * served, since nothing outside `java.awt.dnd` can create a `DropTargetContext`.
 *
 * Every reference to a `java.desktop` class stays behind [TaoAwtDragEvents],
 * which is only touched once [awtBacked] is known to be `true`.
 */
internal object TaoInboundDragEvents {
    /**
     * Whether the events are AWT's. Decided once: neither the module graph nor
     * AWT's headless state changes after startup (the JDK caches the latter on
     * its first read). Reading it does not initialise the AWT toolkit.
     */
    val awtBacked: Boolean by lazy { hasJavaDesktop() && !TaoAwtDragEvents.isHeadless() }

    /**
     * A native image contains every class it references, and its boot layer
     * is the image builder's, so only a JVM is asked for its modules.
     */
    private fun hasJavaDesktop(): Boolean =
        ExecutableRuntime.isGraalVmNativeImage || ModuleLayer.boot().findModule("java.desktop").isPresent

    fun create(
        xPx: Int,
        yPx: Int,
        payload: TaoDragAndDropPayload,
        drop: Boolean,
    ): Any =
        if (awtBacked) {
            TaoAwtDragEvents.create(xPx = xPx, yPx = yPx, payload = payload, drop = drop)
        } else {
            TaoPlainDragEvent(payload = payload, xPx = xPx, yPx = yPx, isDrop = drop)
        }

    /**
     * The pointer position [nativeEvent] carries, in the window's physical
     * pixels: ours, or that of an AWT drop event built by someone else.
     * [Offset.Unspecified] for anything else.
     */
    fun positionOf(nativeEvent: Any?): Offset =
        when {
            nativeEvent is TaoInboundDragEvent -> Offset(nativeEvent.xPx.toFloat(), nativeEvent.yPx.toFloat())
            nativeEvent != null && awtBacked -> TaoAwtDragEvents.positionOf(nativeEvent)
            else -> Offset.Unspecified
        }
}
