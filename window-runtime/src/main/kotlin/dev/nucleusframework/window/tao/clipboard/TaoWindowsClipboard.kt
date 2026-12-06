// `ClipEntry` / `nativeClipEntry` are experimental and `nativeClipboard` is
// deprecated upstream; both are unavoidable when implementing the interfaces.
@file:OptIn(ExperimentalComposeUiApi::class)
@file:Suppress("DEPRECATION")

package dev.nucleusframework.window.tao.clipboard

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Compose [Clipboard] over the Win32 clipboard for the Tao backend on Windows,
 * replacing Compose's AWT one, which starts the AWT toolkit on the first copy
 * or paste. Text, HTML, RTF, images and file lists are read and written
 * natively (see [TaoWindowsClipboardTransferable] and [WindowsClipboardPayload]).
 *
 * An entry carrying none of those (only JVM-local flavors) is handed to
 * [fallback], the inherited AWT clipboard, which may know how to serialize it.
 * That is the one path that still starts the toolkit, and only for such an
 * entry.
 *
 * Win32 clipboard calls are synchronous and legal on any thread, so unlike the
 * GTK one nothing hops to the event loop; reading a foreign [Transferable] may
 * block, so writes go through `Dispatchers.IO` like Compose's own reads do.
 */
internal class TaoWindowsClipboard(
    private val clipboard: TaoWindowsAwtClipboard,
    private val fallback: Clipboard,
) : Clipboard {
    /** The entry we published last, handed back as the same instance while the clipboard still holds it. */
    @Volatile
    private var lastWritten: ClipEntry? = null

    override suspend fun getClipEntry(): ClipEntry? {
        val contents = clipboard.getContents(null) ?: return null
        return lastWritten?.takeIf { it.nativeClipEntry === contents } ?: ClipEntry(contents)
    }

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        lastWritten = null
        if (clipEntry == null) {
            withContext(Dispatchers.IO) { clipboard.clear() }
            return
        }
        val transferable = clipEntry.nativeClipEntry as? Transferable
        if (transferable != null && withContext(Dispatchers.IO) { clipboard.publish(transferable) }) {
            lastWritten = clipEntry
        } else {
            logger.log(Level.FINE, "Clip entry carries no format the Win32 clipboard takes here; handing it to AWT")
            fallback.setClipEntry(clipEntry)
        }
    }

    /** A native `java.awt.datatransfer.Clipboard`, so `Clipboard.awtClipboard` callers stay off the toolkit. */
    override val nativeClipboard: Any get() = clipboard

    private companion object {
        val logger: Logger = Logger.getLogger(TaoWindowsClipboard::class.java.name)
    }
}

/**
 * Blocking counterpart of [TaoWindowsClipboard] for the deprecated
 * `LocalClipboardManager`, so composables still on it share the native
 * clipboard instead of starting AWT's.
 */
internal class TaoWindowsClipboardManager(
    private val clipboard: TaoWindowsAwtClipboard,
    private val fallback: ClipboardManager,
) : ClipboardManager {
    override fun getText(): AnnotatedString? {
        val contents = clipboard.getContents(null) ?: return null
        if (!contents.isDataFlavorSupported(DataFlavor.stringFlavor)) return null
        return (runCatching { contents.getTransferData(DataFlavor.stringFlavor) }.getOrNull() as? String)
            ?.let(::AnnotatedString)
    }

    override fun setText(annotatedString: AnnotatedString) {
        clipboard.setContents(StringSelection(annotatedString.text), null)
    }

    override fun hasText(): Boolean = clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)

    override fun getClip(): ClipEntry? = clipboard.getContents(null)?.let(::ClipEntry)

    override fun setClip(clipEntry: ClipEntry?) {
        if (clipEntry == null) {
            clipboard.clear()
            return
        }
        val transferable = clipEntry.nativeClipEntry as? Transferable
        if (transferable == null || !clipboard.publish(transferable)) fallback.setClip(clipEntry)
    }

    override val nativeClipboard: Any get() = clipboard
}
