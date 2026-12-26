package dev.nucleusframework.application

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.document.DocumentWriter
import dev.nucleusframework.document.PageCanvas
import dev.nucleusframework.print.PrintDialog
import dev.nucleusframework.print.PrintException
import dev.nucleusframework.print.PrintParent
import dev.nucleusframework.print.PrintResult
import dev.nucleusframework.print.PrintScaling
import dev.nucleusframework.window.tao.TaoWindow
import dev.nucleusframework.window.tao.XdgPortalParent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Shows the system's print dialog, attached to this window, and prints what [document] draws: see
 * [PrintDialog.print].
 *
 * ```kotlin
 * val window = LocalNucleusWindow.current
 * scope.launch {
 *     window.print("Report") {
 *         val font = font(ttf)
 *         page(PageSize.A4) { text(font, 12f, 72f, 720f, "Hello") }
 *     }
 * }
 * ```
 *
 * Requires `nucleus.print` on the app's classpath; `nucleus-application` never ships it.
 *
 * @throws PrintException when the dialog cannot be shown or the document cannot be printed
 */
public suspend fun NucleusWindow.print(
    title: String,
    scaling: PrintScaling = PrintScaling.ShrinkToFit,
    document: DocumentWriter<PageCanvas>.() -> Unit,
): PrintResult {
    val window = unsafe.taoWindow
    if (window == null || Platform.Current != Platform.Linux) {
        return PrintDialog.print(title, window?.printParent() ?: PrintParent.Auto, scaling, document)
    }
    // The Wayland export blocks until the compositor answers, so keep it off the UI thread. NonCancellable: one
    // resolved as the caller is cancelled must still be closed.
    val export = withContext(Dispatchers.IO + NonCancellable) { window.xdgPortalParent() }
    try {
        return PrintDialog.print(
            title,
            export?.let {
                PrintParent.Linux(it.portalParent)
            } ?: PrintParent.Auto,
            scaling,
            document,
        )
    } finally {
        // The dialog has answered, or its parent goes with the caller
        (export as? XdgPortalParent.Wayland)?.close()
    }
}

private fun TaoWindow.printParent(): PrintParent? =
    when (Platform.Current) {
        Platform.Windows -> nativeHandle.takeIf { it != 0L }?.let(PrintParent::Windows)
        Platform.MacOS -> nsWindowHandle?.let(PrintParent::MacOs)
        else -> null
    }
