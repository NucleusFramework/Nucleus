package dev.nucleusframework.window.tao.clipboard

import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsClipboardBridge
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.logging.Level
import java.util.logging.Logger

/**
 * The Win32 clipboard as a `java.awt.datatransfer.Clipboard`, without the AWT
 * toolkit: `Toolkit.getSystemClipboard()` starts `WToolkit` (its thread, the
 * EDT) on the first copy or paste, which a Tao app must never do (see
 * `docs/internals/awt-toolkit-free.md`).
 *
 * A `Clipboard` subclass rather than a bare helper because Compose's own text
 * fields read `Clipboard.awtClipboard` synchronously (paste enablement of the
 * context menu and the text toolbar): handing them this object keeps those
 * reads native too. The class itself is a plain data type, it starts nothing.
 *
 * [ownerHwnd] is the Tao window the clipboard is opened for; on a write it
 * becomes the clipboard owner. State that must outlive a window (the entry we
 * published last) lives in [TaoWindowsClipboardState], shared by every window,
 * so a copy in one window pastes with its styles in another.
 */
internal class TaoWindowsAwtClipboard(
    private val ownerHwnd: () -> Long,
) : Clipboard("System") {
    @Synchronized
    override fun getContents(requestor: Any?): Transferable? {
        val sequence = NativeTaoWindowsClipboardBridge.nativeSequenceNumber()
        TaoWindowsClipboardState.published(sequence)?.let { return it }
        val owner = ownerHwnd()
        val formats = NativeTaoWindowsClipboardBridge.nativeAvailableFormats(owner) ?: return null
        val text =
            if (NativeTaoWindowsClipboardBridge.CF_UNICODETEXT in formats) {
                NativeTaoWindowsClipboardBridge
                    .nativeReadRaw(owner, NativeTaoWindowsClipboardBridge.CF_UNICODETEXT)
                    ?.let(::decodeUnicodeText)
            } else {
                null
            }
        val transferable = TaoWindowsClipboardTransferable(owner, sequence, formats, text)
        return if (transferable.isEmpty) null else transferable
    }

    @Synchronized
    override fun setContents(
        contents: Transferable?,
        owner: ClipboardOwner?,
    ) {
        if (contents == null) {
            clear()
        } else if (!publish(contents, owner)) {
            logger.log(Level.FINE, "Transferable carries no format the Win32 clipboard is written with here")
        }
    }

    /**
     * Writes every format of [contents] this class knows. False when it carries
     * none of them; a clipboard held by another process counts as handled
     * (left unchanged, as AWT does).
     */
    @Synchronized
    fun publish(
        contents: Transferable,
        owner: ClipboardOwner? = null,
    ): Boolean {
        val payload = WindowsClipboardPayload.from(contents) ?: return false
        if (payload.publish(ownerHwnd())) {
            TaoWindowsClipboardState.onPublished(
                this,
                NativeTaoWindowsClipboardBridge.nativeSequenceNumber(),
                contents,
                owner,
            )
        } else {
            logger.log(Level.FINE, "Win32 clipboard unavailable; left unchanged")
        }
        return true
    }

    /** Empties the clipboard. */
    @Synchronized
    fun clear() {
        if (NativeTaoWindowsClipboardBridge.nativeClear(ownerHwnd())) TaoWindowsClipboardState.onCleared()
    }

    override fun getAvailableDataFlavors(): Array<DataFlavor> = getContents(null)?.transferDataFlavors ?: emptyArray()

    override fun isDataFlavorAvailable(flavor: DataFlavor): Boolean =
        getContents(null)?.isDataFlavorSupported(flavor) == true

    override fun getData(flavor: DataFlavor): Any =
        getContents(null)?.getTransferData(flavor) ?: throw UnsupportedFlavorException(flavor)

    private companion object {
        val logger: Logger = Logger.getLogger(TaoWindowsAwtClipboard::class.java.name)
    }
}

/**
 * Process-wide memory of the last entry this process published, keyed by the
 * clipboard sequence number its write produced.
 *
 * Compose's `AnnotatedString` flavor is JVM-local and cannot be put on the
 * Win32 clipboard (AWT cannot either; it keeps the Java object while it owns
 * the clipboard). Handing back the original [Transferable] while the sequence
 * number is unchanged gives the same result: span styles survive a copy /
 * paste inside the app, and any write by another process ends it.
 *
 * It also delivers [ClipboardOwner.lostOwnership], lazily: on the next read or
 * write after another process replaced our entry.
 */
internal object TaoWindowsClipboardState {
    private class Published(
        val clipboard: Clipboard,
        val sequence: Int,
        val contents: Transferable,
        val owner: ClipboardOwner?,
    )

    @Volatile
    private var published: Published? = null

    /** Our own entry when the clipboard still holds it ([sequence] unchanged), else null. */
    fun published(sequence: Int): Transferable? {
        val current = published ?: return null
        if (sequence != 0 && current.sequence == sequence) return current.contents
        lose(current)
        return null
    }

    fun onPublished(
        clipboard: Clipboard,
        sequence: Int,
        contents: Transferable,
        owner: ClipboardOwner?,
    ) {
        val previous = published
        published = Published(clipboard, sequence, contents, owner)
        if (previous != null &&
            previous.owner !== owner
        ) {
            previous.owner?.lostOwnership(previous.clipboard, previous.contents)
        }
    }

    fun onCleared() {
        published?.let(::lose)
    }

    @Synchronized
    private fun lose(lost: Published) {
        if (published !== lost) return
        published = null
        runCatching { lost.owner?.lostOwnership(lost.clipboard, lost.contents) }
    }
}

/**
 * Every format of a [Transferable] the Win32 clipboard is written with here,
 * published together in one `EmptyClipboard` transaction (unlike a GTK
 * selection, the Win32 clipboard holds several formats at once). Order is the
 * one readers see: richest first, plain text last, like Chromium and Office.
 */
internal class WindowsClipboardPayload private constructor(
    private val text: String?,
    private val html: String?,
    private val rtf: ByteArray?,
    private val image: BufferedImage?,
    private val png: ByteArray?,
    private val files: List<File>,
) {
    private val isEmpty: Boolean
        get() = listOf(text, html, rtf, image).all { it == null } && files.isEmpty()

    fun publish(owner: Long): Boolean {
        val ids = WindowsClipboardFormatIds
        val formats = ArrayList<Int>()
        val data = ArrayList<ByteArray>()

        fun add(
            format: Int,
            bytes: ByteArray?,
        ) {
            if (format != 0 && bytes != null) {
                formats += format
                data += bytes
            }
        }
        add(ids.png, png)
        add(NativeTaoWindowsClipboardBridge.CF_DIBV5, image?.let(::encodeDibV5))
        add(ids.html, html?.let(::encodeCfHtml))
        add(ids.rtf, rtf?.let(::encodeRtf))
        add(NativeTaoWindowsClipboardBridge.CF_UNICODETEXT, text?.let(::encodeUnicodeText))
        val fileList = files.joinToString("\u0000") { it.absolutePath }.ifEmpty { null }
        return NativeTaoWindowsClipboardBridge.nativeWrite(owner, formats.toIntArray(), data.toTypedArray(), fileList)
    }

    companion object {
        /** Null when [contents] carries nothing publishable (only JVM-local flavors, or nothing at all). */
        fun from(contents: Transferable): WindowsClipboardPayload? {
            val text = contents.read(DataFlavor.stringFlavor) as? String
            val html =
                listOf(
                    DataFlavor.allHtmlFlavor,
                    DataFlavor.fragmentHtmlFlavor,
                    DataFlavor.selectionHtmlFlavor,
                    HtmlStringFlavor,
                ).firstNotNullOfOrNull { contents.read(it) as? String }
            val rtf =
                (contents.read(RtfStreamFlavor) as? InputStream)?.use { it.readBytes() }
                    ?: (contents.read(RtfStringFlavor) as? String)?.toByteArray(Charsets.ISO_8859_1)
            val pngStream = (contents.read(PngStreamFlavor) as? InputStream)?.use { it.readBytes() }
            val image =
                (contents.read(DataFlavor.imageFlavor) as? java.awt.Image)?.toBufferedImage()
                    ?: pngStream?.let(::decodeImage)
            val png = pngStream ?: image?.let(::encodePng)
            val files = (contents.read(DataFlavor.javaFileListFlavor) as? List<*>)?.filterIsInstance<File>().orEmpty()
            val payload = WindowsClipboardPayload(text, html, rtf, image, png, files)
            return if (payload.isEmpty) null else payload
        }

        private fun Transferable.read(flavor: DataFlavor): Any? =
            try {
                if (isDataFlavorSupported(flavor)) getTransferData(flavor) else null
            } catch (_: UnsupportedFlavorException) {
                null
            } catch (_: IOException) {
                null
            }

        private fun java.awt.Image.toBufferedImage(): BufferedImage? {
            if (this is BufferedImage) return this
            val width = getWidth(null)
            val height = getHeight(null)
            if (width <= 0 || height <= 0) return null
            return BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { target ->
                val graphics = target.createGraphics()
                try {
                    graphics.drawImage(this, 0, 0, null)
                } finally {
                    graphics.dispose()
                }
            }
        }
    }
}
