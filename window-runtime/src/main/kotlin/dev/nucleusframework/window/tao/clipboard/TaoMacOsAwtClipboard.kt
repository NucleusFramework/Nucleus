package dev.nucleusframework.window.tao.clipboard

import dev.nucleusframework.window.tao.ffi.NativeTaoMacOsClipboardBridge
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.Transferable
import java.util.logging.Level
import java.util.logging.Logger

/**
 * The general NSPasteboard as a `java.awt.datatransfer.Clipboard` (see
 * [TaoNativeAwtClipboard] for why a `Clipboard` subclass).
 *
 * Unlike the Win32 clipboard, the pasteboard is opened for no window, so every
 * instance is the same clipboard; the entry we published last lives in
 * [ownership], shared by every window, so a copy in one window pastes with its
 * styles in another.
 */
internal class TaoMacOsAwtClipboard : TaoNativeAwtClipboard() {
    @Synchronized
    override fun getContents(requestor: Any?): Transferable? {
        val changeCount = NativeTaoMacOsClipboardBridge.nativeChangeCount()
        ownership.published(changeCount)?.let { return it }
        val types = NativeTaoMacOsClipboardBridge.nativeTypes()?.toSet() ?: return null
        val text = NativeTaoMacOsClipboardBridge.nativeReadString(NativeTaoMacOsClipboardBridge.TYPE_STRING)
        val transferable = TaoMacOsClipboardTransferable(changeCount, types, text)
        return if (transferable.isEmpty) null else transferable
    }

    @Synchronized
    override fun publish(
        contents: Transferable,
        owner: ClipboardOwner?,
    ): Boolean {
        val payload = ClipboardPayload.from(contents) ?: return false
        val changeCount = MacOsClipboardPayload.publish(payload)
        if (changeCount >= 0) {
            ownership.onPublished(this, changeCount, contents, owner)
        } else {
            logger.log(Level.FINE, "NSPasteboard refused the write; left unchanged")
        }
        return true
    }

    @Synchronized
    override fun clear() {
        if (NativeTaoMacOsClipboardBridge.nativeClear() >= 0) ownership.onCleared()
    }

    private companion object {
        val logger: Logger = Logger.getLogger(TaoMacOsAwtClipboard::class.java.name)

        /** One per process: there is one general pasteboard. */
        val ownership = TaoClipboardOwnership()
    }
}

/**
 * Every type of a [ClipboardPayload] the pasteboard is written with, on one
 * item (file URLs aside, one item each), richest first, plain text last, like
 * Safari and TextEdit:
 *
 * - an image as PNG and TIFF (TIFF is what older Cocoa readers ask for, and
 *   what AWT writes);
 * - HTML as given (a fragment or a document: Cocoa readers take both), as
 *   UTF-8 declared by a `<meta>` (see [encodeMacOsHtml]);
 * - RTF bytes;
 * - text as `public.utf8-plain-text`, from which the pasteboard serves the
 *   UTF-16 and legacy text types itself.
 */
internal object MacOsClipboardPayload {
    /** The `changeCount` of the write, or -1 when the pasteboard refused it. */
    fun publish(payload: ClipboardPayload): Long {
        val types = ArrayList<String>()
        val data = ArrayList<ByteArray>()

        fun add(
            type: String,
            bytes: ByteArray?,
        ) {
            if (bytes != null) {
                types += type
                data += bytes
            }
        }
        add(NativeTaoMacOsClipboardBridge.TYPE_PNG, payload.png)
        add(NativeTaoMacOsClipboardBridge.TYPE_TIFF, payload.image?.let { encodeImage(it, "tiff") })
        add(NativeTaoMacOsClipboardBridge.TYPE_HTML, payload.html?.let(::encodeMacOsHtml))
        add(NativeTaoMacOsClipboardBridge.TYPE_RTF, payload.rtf?.let(::trimAtNul))
        add(NativeTaoMacOsClipboardBridge.TYPE_STRING, payload.text?.toByteArray(Charsets.UTF_8))
        val files =
            payload.files
                .map { it.absolutePath }
                .ifEmpty { null }
                ?.toTypedArray()
        return NativeTaoMacOsClipboardBridge.nativeWrite(types.toTypedArray(), data.toTypedArray(), files)
    }
}
