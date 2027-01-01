package dev.nucleusframework.window.tao.dnd

import androidx.compose.ui.geometry.Offset
import dev.nucleusframework.window.tao.TaoDragAndDropPayload
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.datatransfer.Transferable
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetContext
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent

/**
 * Synthetic AWT drag-and-drop events for the Tao backend.
 *
 * Compose's `DragAndDropEvent.awtTransferable` extension (in
 * `compose-ui-desktop`) does:
 *
 * ```
 * when (nativeEvent) {
 *     is DropTargetDragEvent -> nativeEvent.transferable
 *     is DropTargetDropEvent -> nativeEvent.transferable
 *     else -> error("Unrecognized AWT drag event: $nativeEvent")
 * }
 * ```
 *
 * To make `event.awtTransferable` work transparently on the Tao backend, we
 * publish the OS payload as a synthetic [DropTargetDragEvent] /
 * [DropTargetDropEvent] subclass whose [getTransferable] is overridden to
 * return our [TaoDropTransferable] adapter. AWT's class hierarchy requires a
 * real [DropTargetContext] in the constructor — we pin a single shadow
 * `Component`/`DropTarget` pair that is never displayed, mirroring the pattern
 * already used elsewhere in the backend (e.g. the `KEY_TYPED` synthetic
 * `KeyEvent` source).
 *
 * The shadow MUST be a bare [java.awt.Component], never a Swing component: it is
 * created lazily on the first drag ON THE TAO MAIN THREAD (GTK/GLX loop), where a
 * `JPanel`'s Swing L&F / toolkit init would deadlock the app. See [TaoSyntheticKey].
 *
 * The synthetic events also carry the [TaoDragAndDropPayload] directly via
 * [TaoSyntheticDropEvent.payload] / [TaoSyntheticDragEvent.payload]; both are
 * internal, so applications read it through the public
 * [dev.nucleusframework.window.tao.taoPayload] extension.
 *
 * A `DropTarget` cannot be constructed when AWT is headless, and nothing in
 * this file loads on a runtime without `java.desktop`. Only
 * [TaoInboundDragEvents] decides whether these classes are used; nothing else
 * may name them (or [TaoAwtDragEvents]) on a path a drag takes.
 */
internal object TaoSyntheticDropContext {
    private val shadowComponent: java.awt.Component = object : java.awt.Component() {}
    private val shadowDropTarget: DropTarget =
        DropTarget(
            shadowComponent,
            DnDConstants.ACTION_COPY_OR_MOVE,
            null,
            true,
        )

    val context: DropTargetContext get() = shadowDropTarget.dropTargetContext
}

internal class TaoSyntheticDragEvent(
    cursorLocn: Point,
    dropAction: Int,
    private val backingTransferable: Transferable,
    override val payload: TaoDragAndDropPayload,
) : DropTargetDragEvent(
        TaoSyntheticDropContext.context,
        cursorLocn,
        dropAction,
        DnDConstants.ACTION_COPY_OR_MOVE,
    ),
    TaoInboundDragEvent {
    override val xPx: Int get() = location.x
    override val yPx: Int get() = location.y

    override fun getTransferable(): Transferable = backingTransferable

    override fun acceptDrag(dragOperation: Int) { /* synthetic — no real peer to notify */ }

    override fun rejectDrag() { /* synthetic */ }
}

internal class TaoSyntheticDropEvent(
    cursorLocn: Point,
    dropAction: Int,
    private val backingTransferable: Transferable,
    override val payload: TaoDragAndDropPayload,
) : DropTargetDropEvent(
        TaoSyntheticDropContext.context,
        cursorLocn,
        dropAction,
        DnDConstants.ACTION_COPY_OR_MOVE,
    ),
    TaoInboundDragEvent {
    override val xPx: Int get() = location.x
    override val yPx: Int get() = location.y

    override fun getTransferable(): Transferable = backingTransferable

    override fun acceptDrop(dropAction: Int) { /* synthetic — no peer */ }

    override fun rejectDrop() { /* synthetic */ }

    override fun dropComplete(success: Boolean) { /* synthetic — completion handled natively */ }

    override fun isLocalTransfer(): Boolean = false
}

/**
 * The only door from the drag-and-drop path into `java.awt`: everything
 * [TaoInboundDragEvents] needs from AWT, behind plain signatures, so that a
 * runtime without `java.desktop` never links this class.
 */
internal object TaoAwtDragEvents {
    /** AWT's own verdict (system property, else the platform's display check); starts no toolkit. */
    fun isHeadless(): Boolean = GraphicsEnvironment.isHeadless()

    /** The synthetic AWT event of an inbound drag; throws `HeadlessException` when [isHeadless]. */
    fun create(
        xPx: Int,
        yPx: Int,
        payload: TaoDragAndDropPayload,
        drop: Boolean,
    ): Any {
        val cursor = Point(xPx, yPx)
        val transferable = TaoDropTransferable(payload)
        return if (drop) {
            TaoSyntheticDropEvent(
                cursorLocn = cursor,
                dropAction = DnDConstants.ACTION_COPY,
                backingTransferable = transferable,
                payload = payload,
            )
        } else {
            TaoSyntheticDragEvent(
                cursorLocn = cursor,
                dropAction = DnDConstants.ACTION_COPY,
                backingTransferable = transferable,
                payload = payload,
            )
        }
    }

    /** The location of an AWT drop event, [Offset.Unspecified] for any other object. */
    fun positionOf(nativeEvent: Any): Offset =
        when (nativeEvent) {
            is DropTargetDragEvent -> Offset(nativeEvent.location.x.toFloat(), nativeEvent.location.y.toFloat())
            is DropTargetDropEvent -> Offset(nativeEvent.location.x.toFloat(), nativeEvent.location.y.toFloat())
            else -> Offset.Unspecified
        }
}
