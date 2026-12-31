package dev.nucleusframework.window.tao.clipboard

import dev.nucleusframework.window.tao.ffi.NativeTaoMacOsClipboardBridge
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.text.Normalizer

/**
 * A snapshot of the general NSPasteboard as a [Transferable], exposing the
 * flavors AWT's macOS clipboard would for the same types, so code reading a
 * clip entry cannot tell which clipboard served it:
 *
 * - `public.utf8-plain-text` (and every text type the pasteboard converts to
 *   it) → [DataFlavor.stringFlavor];
 * - `public.html` → `text/html` Strings: the whole HTML for
 *   [DataFlavor.allHtmlFlavor], [macOsHtmlFragment] for the others (macOS
 *   HTML has no CF_HTML header);
 * - `public.rtf` → [RtfStreamFlavor] and [RtfStringFlavor];
 * - `public.png`, else `public.tiff` → [DataFlavor.imageFlavor] and [PngStreamFlavor];
 * - `public.file-url` → [DataFlavor.javaFileListFlavor] and [UriListFlavor], paths in NFC.
 *
 * Text is read up front (every paste needs it, and it is small); the rest is
 * read on first use, so pasting text while a screenshot is on the pasteboard
 * moves no image through JNI. A lazy read checks [changeCount] first: once
 * another write replaced the snapshot, the flavor reads as `IOException`, as
 * AWT reports data that is no longer available.
 */
internal class TaoMacOsClipboardTransferable(
    private val changeCount: Long,
    types: Set<String>,
    private val text: String?,
) : Transferable {
    private val bridge = NativeTaoMacOsClipboardBridge
    private val hasHtml = bridge.TYPE_HTML in types
    private val hasRtf = bridge.TYPE_RTF in types
    private val imageType = listOf(bridge.TYPE_PNG, bridge.TYPE_TIFF).firstOrNull { it in types }
    private val hasFiles = bridge.TYPE_FILE_URL in types

    private val html: String? by lazy {
        checkCurrent()
        bridge.nativeReadString(bridge.TYPE_HTML)
    }
    private val fragment: String? by lazy { html?.let(::macOsHtmlFragment) }
    private val rtf: ByteArray? by lazy { read(bridge.TYPE_RTF)?.let(::trimAtNul) }
    private val imageBytes: ByteArray? by lazy { imageType?.let(::read) }

    // Any?, not BufferedImage?: the constructor resolves the lambda's MethodType, which would load
    // the class on every read, text included, and fail without java.desktop (noJavaDesktop).
    private val image: Any? by lazy<Any?> { imageBytes?.let(::decodeImage) }
    private val png: ByteArray? by lazy {
        if (imageType == bridge.TYPE_PNG) {
            imageBytes
        } else {
            checkCurrent()
            bridge.nativeReadTiffAsPng()
        }
    }
    private val files: List<File> by lazy {
        checkCurrent()
        // NSURL hands file paths back decomposed (NFD, the file system
        // representation); the JDK reports macOS paths in NFC.
        bridge.nativeReadFileList()?.map { File(Normalizer.normalize(it, Normalizer.Form.NFC)) }.orEmpty()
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
            if (imageType != null) {
                // Null without java.desktop (noJavaDesktop): PNG bytes only.
                DataFlavor.imageFlavor?.let(::add)
                add(PngStreamFlavor)
            }
            if (hasFiles) {
                add(DataFlavor.javaFileListFlavor)
                add(UriListFlavor)
            }
        }.toTypedArray()

    /** Whether the pasteboard held anything this class can serve. */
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
            UriListFlavor -> files.ifEmpty { null }?.joinToString("\r\n") { it.toURI().toString() }
            else -> null
        } ?: throw IOException("Clipboard no longer holds $flavor")
    }

    private fun read(type: String): ByteArray? {
        checkCurrent()
        return bridge.nativeReadData(type)
    }

    private fun checkCurrent() {
        if (bridge.nativeChangeCount() != changeCount) {
            throw IOException("Clipboard content changed since it was read")
        }
    }
}

// ── public.html ─────────────────────────────────────────────────────────────
// Raw HTML, no header. Cocoa's HTML import (WebKit: TextEdit, Mail, Pages)
// decodes it as Latin-1 unless it declares a charset, so Chromium prefixes
// what it writes with a UTF-8 `<meta>` and strips it again on read; we do the
// same, with Chromium's exact prefix so both strip each other's.

/** The `<meta>` Chromium puts before the HTML it writes on macOS. */
private const val UTF8_META = "<meta charset='utf-8'>"

private val CharsetDeclaration = Regex("<meta\\b[^>]*charset", RegexOption.IGNORE_CASE)

/** [html] as written to `public.html`: with [UTF8_META] in front unless it declares a charset already. */
internal fun encodeMacOsHtml(html: String): ByteArray =
    (if (CharsetDeclaration.containsMatchIn(html)) html else UTF8_META + html).toByteArray(Charsets.UTF_8)

/**
 * The fragment of a `public.html` String: the part between the
 * `<!--StartFragment-->` markers when there are any, else the whole HTML
 * without a leading [UTF8_META] (as AWT, which has no notion of a fragment
 * here, would return it, minus Chromium's prefix).
 */
internal fun macOsHtmlFragment(html: String): String = fragmentBetweenMarkers(html) ?: html.removePrefix(UTF8_META)
