package dev.nucleusframework.window.tao.clipboard

import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/**
 * A snapshot of the GTK selection as a [Transferable], exposing the flavors
 * AWT's X11 clipboard would for the same targets, so code reading a clip entry
 * cannot tell which clipboard served it:
 *
 * - any text target → [DataFlavor.stringFlavor] (GTK picks and converts it);
 * - `text/html` → `text/html` Strings: the whole HTML for
 *   [DataFlavor.allHtmlFlavor], [linuxHtmlFragment] for the others;
 * - `text/rtf` (or `application/rtf`, `text/richtext`) → [RtfStreamFlavor] and [RtfStringFlavor];
 * - `image/png`, else any `image/…` GdkPixbuf decodes → [DataFlavor.imageFlavor] and [PngStreamFlavor];
 * - `text/uri-list` → [DataFlavor.javaFileListFlavor] and [UriListFlavor].
 *
 * Text is fetched up front (every paste needs it, and it is small); the rest
 * on first use, so pasting text while a screenshot is on the clipboard moves
 * no image through JNI. A lazy read checks that the selection is still the one
 * the snapshot saw, as far as GTK tells: ours by serial ([generation]), or not
 * ours. A selection that went from one foreign client to another in between is
 * not detected (X11 and Wayland report it only through the event loop); the
 * read then returns the new owner's data for that target, or `IOException`
 * when it no longer has one, as AWT reports data that is no longer available.
 */
internal class TaoLinuxClipboardTransferable(
    private val generation: Long,
    targets: Set<String>,
    private val text: String?,
    private val fetcher: Fetcher,
) : Transferable {
    /** Blocking reads of the selection, from any thread. */
    interface Fetcher {
        fun contents(target: String): ByteArray?

        fun imagePng(): ByteArray?

        fun uriList(): String?

        fun ownedGeneration(): Long
    }

    private val hasHtml = LinuxClipboardTargets.HTML in targets
    private val rtfTarget = LinuxClipboardTargets.RTF.firstOrNull { it in targets }
    private val hasPng = LinuxClipboardTargets.PNG in targets
    private val hasImage = hasPng || targets.any { it.startsWith(LinuxClipboardTargets.IMAGE_PREFIX) }
    private val hasFiles = LinuxClipboardTargets.URI_LIST in targets

    private val html: String? by lazy { read(LinuxClipboardTargets.HTML)?.let(::decodeLinuxHtml) }
    private val fragment: String? by lazy { html?.let(::linuxHtmlFragment) }
    private val rtf: ByteArray? by lazy { rtfTarget?.let(::read)?.let(::trimAtNul) }
    private val png: ByteArray? by lazy {
        checkCurrent()
        // image/png as published; GdkPixbuf's conversion of any other image
        // target (BMP, TIFF, JPEG…) only when there is none.
        (if (hasPng) fetcher.contents(LinuxClipboardTargets.PNG) else null) ?: fetcher.imagePng()
    }

    // Any?, not BufferedImage?: the constructor resolves the lambda's MethodType, which would load
    // the class on every read, text included, and fail without java.desktop (noJavaDesktop).
    private val image: Any? by lazy<Any?> { png?.let(::decodeImage) }
    private val files: List<File> by lazy {
        checkCurrent()
        parseUriList(fetcher.uriList())
    }

    private val flavors: Array<DataFlavor> =
        buildList {
            if (text != null) add(DataFlavor.stringFlavor)
            if (hasHtml) {
                add(HtmlStringFlavor)
                add(DataFlavor.fragmentHtmlFlavor)
                add(DataFlavor.selectionHtmlFlavor)
                add(DataFlavor.allHtmlFlavor)
            }
            if (rtfTarget != null) {
                add(RtfStreamFlavor)
                add(RtfStringFlavor)
            }
            if (hasImage) {
                // Null without java.desktop (noJavaDesktop): PNG bytes only.
                DataFlavor.imageFlavor?.let(::add)
                add(PngStreamFlavor)
            }
            if (hasFiles) {
                add(DataFlavor.javaFileListFlavor)
                add(UriListFlavor)
            }
        }.toTypedArray()

    /** Whether the selection held anything this class can serve. */
    val isEmpty: Boolean get() = flavors.isEmpty()

    override fun getTransferDataFlavors(): Array<DataFlavor> = flavors.clone()

    override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavors.any { it == flavor }

    override fun getTransferData(flavor: DataFlavor): Any {
        if (!isDataFlavorSupported(flavor)) throw UnsupportedFlavorException(flavor)
        return when (flavor) {
            DataFlavor.stringFlavor -> text
            DataFlavor.allHtmlFlavor -> html
            HtmlStringFlavor, DataFlavor.fragmentHtmlFlavor, DataFlavor.selectionHtmlFlavor -> fragment
            RtfStreamFlavor -> rtf?.let(::ByteArrayInputStream)
            RtfStringFlavor -> rtf?.toString(Charsets.ISO_8859_1)
            DataFlavor.imageFlavor -> image
            PngStreamFlavor -> png?.let(::ByteArrayInputStream)
            DataFlavor.javaFileListFlavor -> files.ifEmpty { null }
            UriListFlavor -> files.ifEmpty { null }?.joinToString("\r\n") { fileUri(it) }
            else -> null
        } ?: throw IOException("Clipboard no longer holds $flavor")
    }

    private fun read(target: String): ByteArray? {
        checkCurrent()
        return fetcher.contents(target)
    }

    private fun checkCurrent() {
        if (fetcher.ownedGeneration() != generation) {
            throw IOException("Clipboard content changed since it was read")
        }
    }
}

/**
 * The MIME targets a GTK selection carries for each format, as Chromium,
 * Firefox, LibreOffice and the GTK file managers write and read them.
 */

internal object LinuxClipboardTargets {
    const val HTML = "text/html"

    /** LibreOffice and Chromium write `text/rtf`; `application/rtf` and `text/richtext` are older spellings. */
    val RTF = listOf("text/rtf", "application/rtf", "text/richtext")

    const val PNG = "image/png"
    const val IMAGE_PREFIX = "image/"
    const val URI_LIST = "text/uri-list"

    /** What Nautilus, Nemo and Caja paste files from: `copy` or `cut`, then one URI per line. */
    const val GNOME_COPIED_FILES = "x-special/gnome-copied-files"

    /** The X11 text atoms GTK registers next to the `text/plain` MIME types. */
    private val TEXT_ATOMS = setOf("UTF8_STRING", "STRING", "TEXT", "COMPOUND_TEXT")

    /** Selection protocol atoms, present whatever the content is. */
    val HOUSEKEEPING = setOf("TARGETS", "TIMESTAMP", "MULTIPLE", "SAVE_TARGETS", "DELETE")

    fun isText(target: String): Boolean = target in TEXT_ATOMS || target.startsWith("text/plain")
}
