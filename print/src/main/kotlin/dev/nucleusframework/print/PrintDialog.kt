package dev.nucleusframework.print

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.document.DocumentWriter
import dev.nucleusframework.document.PageCanvas
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/**
 * The system's print dialog, and what the app draws on the paper chosen there.
 *
 * ```kotlin
 * val result =
 *     PrintDialog.print("Report") {
 *         val font = font(ttf)
 *         page(PageSize.A4) { text(font, 12f, 72f, 720f, "Hello") }
 *     }
 * ```
 *
 * From a Nucleus window, `NucleusWindow.print` (in `nucleus-application`) attaches the dialog to it.
 */
public object PrintDialog {
    /**
     * Whether this desktop can show a print dialog: not a Linux one without the
     * [Print portal](https://flatpak.github.io/xdg-desktop-portal/docs/doc-org.freedesktop.portal.Print.html).
     */
    public suspend fun isAvailable(): Boolean =
        withContext(Dispatchers.IO) { NativePrintBridge.isLoaded && NativePrintBridge.nativeIsAvailable() }

    /**
     * Shows the print dialog and prints what [document] draws, as the user chose. Returns once the job is with the
     * system, not once the paper is out. Never call it where the dialog itself needs the thread: from the main thread
     * it only suspends.
     *
     * [document] adds the fonts and pages of a [DocumentWriter], without `finish()`: it runs once, in the background,
     * before the dialog on macOS, which shows a preview, and after it elsewhere; not at all when the user gives up
     * there. It always draws every page: the ones the user left out are not printed.
     *
     * A page goes in the middle of the sheet, turned when the sheet is not, at the size [scaling] gives. On macOS the
     * dialog has these choices too, and the user's win. On Linux, several pages per sheet depend on the desktop: KDE's
     * dialog offers them but leaves them to apps, and they are not done here.
     *
     * Cancelling the caller prints nothing more, but leaves an open dialog for the user to close.
     *
     * @param title what the job is called in the print queue; GNOME says "Document from <app>" there
     * @throws PrintException when the dialog cannot be shown or the document cannot be printed
     */
    public suspend fun print(
        title: String,
        parent: PrintParent = PrintParent.Auto,
        scaling: PrintScaling = PrintScaling.ShrinkToFit,
        document: DocumentWriter<PageCanvas>.() -> Unit,
    ): PrintResult {
        if (!NativePrintBridge.isLoaded) {
            throw PrintException(PrintError.Unsupported, "The nucleus_print native library is unavailable")
        }
        val job = PrintJob(title, parent, scaling, document)
        // Waiting for the user blocks a thread. In a scope of its own, for a cancelled caller not to wait too
        val printing =
            CoroutineScope(Dispatchers.IO).async {
                if (Platform.Current == Platform.MacOS) job.printPreviewed(this) else job.printAnswered(this)
            }
        try {
            return printing.await()
        } catch (e: CancellationException) {
            printing.cancel()
            throw e
        }
    }
}

/** How a [PrintDialog.print] that did not fail ended. */
public enum class PrintResult {
    /** The job is with the system. */
    Printed,

    /** The user closed the dialog without printing. */
    Canceled,
}

/**
 * The size of a page on paper. The sheet is counted whole, to its edges, though printers leave these white; macOS alone
 * counts what the printer can reach, so a page as large as the sheet comes out a little smaller there.
 */
public enum class PrintScaling {
    /** As it is, or smaller when the sheet is. */
    ShrinkToFit,

    /** As large as the sheet allows. */
    Fit,

    /** As it is, cut at the edges of a smaller sheet. */
    ActualSize,
}

/**
 * The window a print dialog is attached to.
 *
 * With Tao windows: `PrintParent.Windows(window.nativeHandle)`, `PrintParent.MacOs(window.nsWindowHandle!!)`,
 * `PrintParent.Linux(window.xdgPortalParent()!!.portalParent)`; `NucleusWindow.print` resolves all of this.
 */
public sealed interface PrintParent {
    /** The app's frontmost window; none on Linux, where only the caller can name it. */
    public data object Auto : PrintParent

    /** A Windows `HWND`; a child window resolves to its top-level window. */
    public data class Windows(
        public val hwnd: Long,
    ) : PrintParent

    /** A macOS `NSWindow*`, whose sheet the dialog is. */
    public data class MacOs(
        public val nsWindow: Long,
    ) : PrintParent

    /**
     * An XDG portal
     * [parent window identifier](https://flatpak.github.io/xdg-desktop-portal/docs/window-identifiers.html):
     * `x11:<hex xid>` or `wayland:<xdg-foreign handle>`. A Wayland handle must stay exported until
     * [PrintDialog.print] returns.
     */
    public data class Linux(
        public val portalParent: String,
    ) : PrintParent
}

/**
 * Why [PrintDialog.print] failed. The native bridge reports these by ordinal
 * (`src/main/native/src/error.rs`): only ever append.
 */
public enum class PrintError {
    /** This desktop has no print dialog for apps, or the native bridge is unavailable. */
    Unsupported,

    /** Windows alone needs one: no window to attach the dialog to. */
    NoWindow,

    /** No printer is installed (Windows). */
    NoPrinter,

    /** The document has none of the pages the user asked for. */
    NoPages,

    /** Writing or reading the document failed. */
    Io,

    /** The platform's API failed; see the message. */
    Platform,
}

/** Thrown by [PrintDialog.print]; [error] says why. */
public class PrintException(
    public val error: PrintError,
    message: String? = null,
    cause: Throwable? = null,
) : Exception(message ?: error.name, cause)
