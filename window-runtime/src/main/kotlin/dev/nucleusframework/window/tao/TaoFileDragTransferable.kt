package dev.nucleusframework.window.tao

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.draganddrop.DragAndDropTransferable

/**
 * Local files offered to a native outbound drag without an AWT `Transferable`.
 *
 * Applications that keep `java.awt` out of their own sources hand the paths
 * straight to the Tao drag-and-drop manager, which exports them like
 * `DataFlavor.javaFileListFlavor`.
 */
@OptIn(ExperimentalComposeUiApi::class)
public class TaoFileDragTransferable(
    files: List<String>,
) : DragAndDropTransferable {
    /** Raw platform paths, not URLs; percent sequences and Unicode are preserved. */
    public val files: List<String> = files.toList()
}
