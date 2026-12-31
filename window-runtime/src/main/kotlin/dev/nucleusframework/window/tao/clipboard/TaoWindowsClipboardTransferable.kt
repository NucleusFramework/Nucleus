package dev.nucleusframework.window.tao.clipboard

import dev.nucleusframework.internal.nojavadesktop.NoJavaDesktopHooks
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsClipboardBridge
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/**
 * The formats of the Win32 clipboard [TaoWindowsAwtClipboard] knows how to read,
 * resolved once per process (`RegisterClipboardFormatW` ids are stable for the
 * session).
 */
internal object WindowsClipboardFormatIds {
    val html: Int by lazy { NativeTaoWindowsClipboardBridge.nativeRegisterFormat("HTML Format") }
    val rtf: Int by lazy { NativeTaoWindowsClipboardBridge.nativeRegisterFormat("Rich Text Format") }

    /** "PNG" is what Chromium, Office and the Snipping Tool write; "image/png" is GTK's and Firefox's. */
    val png: Int by lazy { NativeTaoWindowsClipboardBridge.nativeRegisterFormat("PNG") }
    val pngMime: Int by lazy { NativeTaoWindowsClipboardBridge.nativeRegisterFormat("image/png") }
}

/**
 * A snapshot of the Win32 clipboard as a [Transferable], exposing the flavors
 * AWT's Windows clipboard would for the same formats, so code reading a clip
 * entry cannot tell which clipboard served it:
 *
 * - CF_UNICODETEXT → [DataFlavor.stringFlavor];
 * - "HTML Format" → `text/html` Strings: the fragment for [HtmlStringFlavor],
 *   [DataFlavor.fragmentHtmlFlavor] and (absent a selection) [DataFlavor.selectionHtmlFlavor],
 *   the whole context for [DataFlavor.allHtmlFlavor];
 * - "Rich Text Format" → [RtfStreamFlavor] and [RtfStringFlavor];
 * - "PNG", else CF_DIBV5 / CF_DIB → [DataFlavor.imageFlavor] and [PngStreamFlavor];
 * - CF_HDROP → [DataFlavor.javaFileListFlavor] and [UriListFlavor].
 *
 * Text is read up front (every paste needs it, and it is small); the rest is
 * read on first use, so pasting text while a screenshot is on the clipboard
 * moves no image through JNI. A lazy read checks [sequence] first: once
 * another write replaced the snapshot, the flavor reads as `IOException`, as
 * AWT reports data that is no longer available.
 */
internal class TaoWindowsClipboardTransferable(
    private val owner: Long,
    private val sequence: Int,
    formats: IntArray,
    private val text: String?,
) : Transferable {
    private val ids = WindowsClipboardFormatIds
    private val hasHtml = ids.html != 0 && ids.html in formats
    private val hasRtf = ids.rtf != 0 && ids.rtf in formats
    private val imageFormat =
        listOf(ids.png, ids.pngMime, NativeTaoWindowsClipboardBridge.CF_DIBV5, NativeTaoWindowsClipboardBridge.CF_DIB)
            .firstOrNull { it != 0 && it in formats }
    private val hasFiles = NativeTaoWindowsClipboardBridge.CF_HDROP in formats

    private val html: CfHtml? by lazy { read(ids.html)?.let(::decodeCfHtml) }
    private val rtf: ByteArray? by lazy { read(ids.rtf)?.let(::trimAtNul) }

    // Any?, not BufferedImage?: the constructor resolves the lambda's MethodType, which would load
    // the class on every read, text included, and fail without java.desktop (noJavaDesktop).
    private val image: Any? by lazy<Any?> { readImage() }
    private val png: ByteArray? by lazy {
        when {
            imageFormat == ids.png || imageFormat == ids.pngMime -> read(imageFormat)
            NoJavaDesktopHooks.isAbsent -> read(imageFormat)?.let(::dibToPng)
            else -> (image as BufferedImage?)?.let(::encodePng)
        }
    }
    private val files: List<File> by lazy {
        checkCurrent()
        NativeTaoWindowsClipboardBridge
            .nativeReadFileList(owner)
            ?.split('\u0000')
            ?.filter { it.isNotEmpty() }
            ?.map(::File)
            .orEmpty()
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
            if (hasRtf) {
                add(RtfStreamFlavor)
                add(RtfStringFlavor)
            }
            if (imageFormat != null) {
                // Null without java.desktop (noJavaDesktop): PNG bytes only.
                DataFlavor.imageFlavor?.let(::add)
                add(PngStreamFlavor)
            }
            if (hasFiles) {
                add(DataFlavor.javaFileListFlavor)
                add(UriListFlavor)
            }
        }.toTypedArray()

    /** Whether the clipboard held anything this class can serve. */
    val isEmpty: Boolean get() = flavors.isEmpty()

    override fun getTransferDataFlavors(): Array<DataFlavor> = flavors.clone()

    override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavors.any { it == flavor }

    override fun getTransferData(flavor: DataFlavor): Any {
        if (!isDataFlavorSupported(flavor)) throw UnsupportedFlavorException(flavor)
        return when (flavor) {
            DataFlavor.stringFlavor -> text
            DataFlavor.allHtmlFlavor -> html?.document
            DataFlavor.selectionHtmlFlavor -> html?.let { it.selection ?: it.fragment }
            HtmlStringFlavor, DataFlavor.fragmentHtmlFlavor -> html?.fragment
            RtfStreamFlavor -> rtf?.let(::ByteArrayInputStream)
            RtfStringFlavor -> rtf?.toString(Charsets.ISO_8859_1)
            DataFlavor.imageFlavor -> image
            PngStreamFlavor -> png?.let(::ByteArrayInputStream)
            DataFlavor.javaFileListFlavor -> files.ifEmpty { null }
            UriListFlavor -> files.ifEmpty { null }?.joinToString("\r\n") { it.toURI().toString() }
            else -> null
        } ?: throw IOException("Clipboard no longer holds $flavor")
    }

    private fun readImage(): BufferedImage? {
        val format = imageFormat ?: return null
        val bytes = read(format) ?: return null
        return if (format == ids.png || format == ids.pngMime) decodeImage(bytes) else decodeDib(bytes)
    }

    private fun read(format: Int?): ByteArray? {
        if (format == null || format == 0) return null
        checkCurrent()
        return NativeTaoWindowsClipboardBridge.nativeReadRaw(owner, format)
    }

    private fun checkCurrent() {
        if (NativeTaoWindowsClipboardBridge.nativeSequenceNumber() != sequence) {
            throw IOException("Clipboard content changed since it was read")
        }
    }
}
