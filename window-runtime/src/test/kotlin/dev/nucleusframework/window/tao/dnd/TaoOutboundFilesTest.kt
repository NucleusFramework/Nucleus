package dev.nucleusframework.window.tao.dnd

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.draganddrop.DragAndDropTransferAction
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.DragAndDropTransferable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.PlatformDragAndDropSource
import dev.nucleusframework.window.tao.TaoFileDragTransferable
import java.awt.datatransfer.StringSelection
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Outbound file drags without an AWT Transferable. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class TaoOutboundFilesTest {
    @Test
    fun `native paths reach the launcher unchanged and complete once`() {
        val tmp = System.getProperty("java.io.tmpdir")
        val paths = listOf("zażółć %20 report.txt", "second.txt").map { File(tmp, it).path }.toMutableList()
        val payload = TaoFileDragTransferable(paths)
        paths.clear()
        var request: TaoDragAndDropManager.OutboundRequest? = null
        var complete: ((DragAndDropTransferAction?) -> Unit)? = null
        val completed = mutableListOf<DragAndDropTransferAction?>()
        val manager =
            manager { data, callback ->
                request = data
                complete = callback
                true
            }
        val source =
            Source(
                DragAndDropTransferData(
                    payload,
                    listOf(DragAndDropTransferAction.Copy),
                    onTransferCompleted = { completed += it },
                ),
            )
        manager.requestDragAndDropTransfer(source, Offset.Zero)
        assertTrue(source.started)
        assertTrue(source.inProgress())
        assertEquals(payload.files, assertNotNull(request).files.map { it.path })
        assertNull(assertNotNull(request).text)
        assertNull(assertNotNull(request).privateData)
        assertEquals(listOf(DragAndDropTransferAction.Copy), assertNotNull(request).supportedActions)
        assertNotNull(complete).invoke(DragAndDropTransferAction.Copy)
        assertFalse(source.inProgress())
        assertEquals(listOf<DragAndDropTransferAction?>(DragAndDropTransferAction.Copy), completed)
    }

    @Test
    fun `empty native payload does not launch a drag`() {
        val manager = manager { _, _ -> error("Empty payload must not launch") }
        val payload = TaoFileDragTransferable(emptyList())
        val source = Source(DragAndDropTransferData(payload, listOf(DragAndDropTransferAction.Copy)))
        manager.requestDragAndDropTransfer(source, Offset.Zero)
        assertFalse(source.started)
    }

    @Test
    fun `launcher refusal leaves no active transfer`() {
        val manager = manager { _, _ -> false }
        val payload = TaoFileDragTransferable(listOf("/tmp/test"))
        val source = Source(DragAndDropTransferData(payload, listOf(DragAndDropTransferAction.Copy)))
        manager.requestDragAndDropTransfer(source, Offset.Zero)
        assertFalse(source.started)
        assertFalse(source.inProgress())
    }

    @Test
    fun `AWT text sources still work`() {
        var text: String? = null
        val manager =
            manager { request, _ ->
                text = request.text
                true
            }
        val source =
            Source(
                DragAndDropTransferData(
                    DragAndDropTransferable(StringSelection("legacy ✓")),
                    listOf(DragAndDropTransferAction.Copy),
                ),
            )
        manager.requestDragAndDropTransfer(source, Offset.Zero)
        assertTrue(source.started)
        assertEquals("legacy ✓", text)
    }

    private fun manager(launcher: TaoDragAndDropManager.OutboundLauncher): TaoDragAndDropManager =
        TaoDragAndDropManager({ error("Outbound drag must not access the scene root") }, launcher)

    private class Source(
        private val data: DragAndDropTransferData,
    ) : PlatformDragAndDropSource {
        var started = false
        var inProgress: () -> Boolean = { false }

        override fun PlatformDragAndDropSource.StartTransferScope.startDragAndDropTransfer(
            offset: Offset,
            isTransferStarted: () -> Boolean,
        ) {
            inProgress = isTransferStarted
            started = startDragAndDropTransfer(data, Size(16f, 16f)) {}
        }
    }
}
