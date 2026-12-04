package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferAction
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.DragAndDropTransferable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.TaoDnDDiagnostics
import dev.nucleusframework.window.tao.TaoDragAndDropPayload
import dev.nucleusframework.window.tao.taoPayload
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * #1022 — inbound drag-and-drop on macOS must take what is not a file: text
 * and links. Real OS input through the AWT Robot: a Compose
 * `dragAndDropSource` in the top half starts a real `NSDraggingSession`
 * (`nativeStartDrag`), the Robot carries it to the `dragAndDropTarget` in the
 * bottom half, and the drop goes through `macos/dnd.m`'s swizzled
 * `NSDraggingDestination` methods like a drag from any other application.
 */
internal object MacOsInboundDndHeadfulCases {
    fun all(): List<TaoWindowTestCase> =
        listOf(
            dragCase(
                name = "#1022 a text drag reaches the target as text",
                transferable = { Offered(text = DRAGGED_TEXT) },
            ) { payload ->
                check(payload.text == DRAGGED_TEXT) { "text=${payload.text}" }
                check(payload.files.isEmpty()) { "files=${payload.files}" }
                check(payload.uris.isEmpty()) { "uris=${payload.uris}" }
            },
            dragFile().let { file ->
                dragCase(
                    name = "#1022 a file drag still reaches the target as a file, never as a URI",
                    transferable = { Offered(files = listOf(file)) },
                ) { payload ->
                    check(payload.files == listOf(file.absolutePath)) { "files=${payload.files}" }
                    check(payload.uris.isEmpty()) { "uris=${payload.uris}" }
                }
            },
            dragFile().let { file ->
                dragCase(
                    name = "#1022 a file and text dragged together reach the target as both",
                    transferable = { Offered(files = listOf(file), text = DRAGGED_TEXT) },
                ) { payload ->
                    check(payload.files == listOf(file.absolutePath)) { "files=${payload.files}" }
                    check(payload.text == DRAGGED_TEXT) { "text=${payload.text}" }
                    check(payload.uris.isEmpty()) { "uris=${payload.uris}" }
                }
            },
        )

    @OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
    private fun dragCase(
        name: String,
        transferable: () -> Transferable,
        verify: (TaoDragAndDropPayload) -> Unit,
    ): TaoWindowTestCase {
        val log = DropLog()
        val scene = AtomicReference(IntSize.Zero)
        return TaoWindowTestCase(
            name = name,
            skip = ::macOnly,
            size = DpSize(WINDOW_W_DP.dp, WINDOW_H_DP.dp),
            paintDefaultBackground = false,
            content = {
                val target =
                    remember(log) {
                        object : DragAndDropTarget {
                            override fun onEntered(event: DragAndDropEvent) {
                                log.entered.incrementAndGet()
                            }

                            override fun onMoved(event: DragAndDropEvent) {
                                log.moved.incrementAndGet()
                            }

                            override fun onDrop(event: DragAndDropEvent): Boolean {
                                log.dropped.set(event.taoPayload)
                                return true
                            }
                        }
                    }
                Column(Modifier.fillMaxSize().onGloballyPositioned { scene.set(it.size) }) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .background(Color(SOURCE_COLOR))
                            .dragAndDropSource(
                                transferData = {
                                    DragAndDropTransferData(
                                        transferable = DragAndDropTransferable(transferable()),
                                        supportedActions = listOf(DragAndDropTransferAction.Copy),
                                    )
                                },
                            ),
                    )
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .background(Color(TARGET_COLOR))
                            .dragAndDropTarget(shouldStartDragAndDrop = { true }, target = target),
                    )
                }
            },
        ) {
            awaitUntil("scene measured") { scene.get().width > 0 }
            val size = scene.get()
            val driver = RobotPointerDriver(window) { scene.get() }
            val from = Offset(size.width / 2f, size.height * SOURCE_FY)
            val to = Offset(size.width / 2f, size.height * TARGET_FY)
            window.focus()
            settle()
            driver.moveTo(from)
            driver.press()
            try {
                // Small steps first so Compose sees the drag past its touch
                // slop and opens the native session, then on to the target.
                for (step in 1..DRAG_STEPS) {
                    val t = step.toFloat() / DRAG_STEPS
                    driver.moveTo(Offset(from.x, from.y + (to.y - from.y) * t))
                    settle(STEP_MILLIS)
                }
                // Hover a little so AppKit sends draggingUpdated: at rest.
                driver.moveTo(Offset(to.x + HOVER_JIGGLE_PX, to.y))
                settle(STEP_MILLIS)
                driver.moveTo(to)
                settle(STEP_MILLIS)
            } finally {
                driver.release()
            }

            awaitUntil("the drop reached the target", detail = log::describe) { log.dropped.get() != null }
            check(log.entered.get() >= 1) { "onEntered never ran: ${log.describe()}" }
            check(log.moved.get() >= 1) { "onMoved never ran: ${log.describe()}" }
            verify(checkNotNull(log.dropped.get()))
        }
    }

    private fun macOnly(): String? =
        if (Platform.Current != Platform.MacOS) "macOS NSDraggingDestination" else robotDriverSkipReason()

    private fun dragFile(): File =
        File.createTempFile("nucleus-1022-", ".txt").apply {
            deleteOnExit()
            writeText("dragged by #1022")
        }

    private class DropLog {
        val entered = AtomicInteger()
        val moved = AtomicInteger()
        val dropped = AtomicReference<TaoDragAndDropPayload?>(null)

        fun describe(): String {
            val p = dropped.get()
            val payload = p?.let { "files=${it.files} text=${it.text} uris=${it.uris}" }
            return "entered=${entered.get()} moved=${moved.get()} dropped=$payload " +
                "dnd=${TaoDnDDiagnostics.lastMessage.value}"
        }
    }

    /** Offers files (`javaFileListFlavor`) and/or text (`stringFlavor`). */
    private class Offered(
        private val files: List<File> = emptyList(),
        private val text: String? = null,
    ) : Transferable {
        private val flavors =
            buildList {
                if (files.isNotEmpty()) add(DataFlavor.javaFileListFlavor)
                if (text != null) add(DataFlavor.stringFlavor)
            }.toTypedArray()

        override fun getTransferDataFlavors(): Array<DataFlavor> = flavors

        override fun isDataFlavorSupported(flavor: DataFlavor?): Boolean = flavor in flavors

        override fun getTransferData(flavor: DataFlavor?): Any =
            when (flavor) {
                DataFlavor.javaFileListFlavor if files.isNotEmpty() -> files
                DataFlavor.stringFlavor if text != null -> text
                else -> throw UnsupportedFlavorException(flavor)
            }
    }

    private const val DRAGGED_TEXT = "dragged text #1022 — ünïcødé 🙂"
    private const val WINDOW_W_DP = 420
    private const val WINDOW_H_DP = 420
    private const val SOURCE_FY = 0.25f
    private const val TARGET_FY = 0.75f
    private const val DRAG_STEPS = 12
    private const val STEP_MILLIS = 40L
    private const val HOVER_JIGGLE_PX = 6f
    private const val SOURCE_COLOR = 0xFF3B6EA5
    private const val TARGET_COLOR = 0xFF4E8A4E
}
