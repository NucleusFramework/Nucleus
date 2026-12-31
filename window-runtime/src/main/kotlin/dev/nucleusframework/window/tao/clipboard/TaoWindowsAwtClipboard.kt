package dev.nucleusframework.window.tao.clipboard

import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsClipboardBridge
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.Transferable
import java.util.logging.Level
import java.util.logging.Logger

/**
 * The Win32 clipboard as a `java.awt.datatransfer.Clipboard` (see
 * [TaoNativeAwtClipboard] for why a `Clipboard` subclass).
 *
 * [ownerHwnd] is the Tao window the clipboard is opened for; on a write it
 * becomes the clipboard owner. State that must outlive a window (the entry we
 * published last) lives in [ownership], shared by every window, so a copy in
 * one window pastes with its styles in another.
 */
internal class TaoWindowsAwtClipboard(
    private val ownerHwnd: () -> Long,
) : TaoNativeAwtClipboard() {
    @Synchronized
    override fun getContents(requestor: Any?): Transferable? {
        val sequence = NativeTaoWindowsClipboardBridge.nativeSequenceNumber()
        ownership.published(sequence.toLong())?.let { return it }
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
    override fun publish(
        contents: Transferable,
        owner: ClipboardOwner?,
    ): Boolean {
        val payload = ClipboardPayload.from(contents) ?: return false
        if (WindowsClipboardPayload.publish(payload, ownerHwnd())) {
            ownership.onPublished(
                this,
                NativeTaoWindowsClipboardBridge.nativeSequenceNumber().toLong(),
                contents,
                owner,
            )
        } else {
            logger.log(Level.FINE, "Win32 clipboard unavailable; left unchanged")
        }
        return true
    }

    @Synchronized
    override fun clear() {
        if (NativeTaoWindowsClipboardBridge.nativeClear(ownerHwnd())) ownership.onCleared()
    }

    private companion object {
        val logger: Logger = Logger.getLogger(TaoWindowsAwtClipboard::class.java.name)

        /** One per process: the Win32 clipboard is one, whichever window opened it. */
        val ownership = TaoClipboardOwnership()
    }
}

/**
 * Every format of a [ClipboardPayload] the Win32 clipboard is written with,
 * published together in one `EmptyClipboard` transaction (unlike a GTK
 * selection, the Win32 clipboard holds several formats at once). Order is the
 * one readers see: richest first, plain text last, like Chromium and Office.
 */
internal object WindowsClipboardPayload {
    fun publish(
        payload: ClipboardPayload,
        owner: Long,
    ): Boolean {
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
        add(ids.png, payload.png)
        // Without java.desktop (noJavaDesktop) the payload has PNG bytes only.
        val dib = payload.image?.let(::encodeDibV5) ?: payload.png?.let(::pngToDibV5)
        add(NativeTaoWindowsClipboardBridge.CF_DIBV5, dib)
        add(ids.html, payload.html?.let(::encodeCfHtml))
        add(ids.rtf, payload.rtf?.let(::encodeRtf))
        add(NativeTaoWindowsClipboardBridge.CF_UNICODETEXT, payload.text?.let(::encodeUnicodeText))
        val fileList = payload.files.joinToString("\u0000") { it.absolutePath }.ifEmpty { null }
        return NativeTaoWindowsClipboardBridge.nativeWrite(owner, formats.toIntArray(), data.toTypedArray(), fileList)
    }
}
