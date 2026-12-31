package dev.nucleusframework.window.tao.ffi

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

/**
 * JNI bridge to the general NSPasteboard (`macos/clipboard.m`), so a Tao app
 * never starts the AWT toolkit on copy / paste. The symbols live in
 * `libnucleus_tao_dnd.dylib` beside the drag-and-drop ones, which
 * [NativeTaoMacOsDndBridge] loads.
 *
 * Format-agnostic on purpose: types are pasteboard type identifiers
 * (`public.utf8-plain-text`, `public.html`, …), data is read as a String
 * (decoded by `stringForType:`) or raw bytes and written as bytes, and every codec is Kotlin
 * (`TaoMacOsClipboardTransferable.kt`). Only file URLs and the TIFF to PNG conversion are typed
 * natively.
 *
 * Every entry point may be called from any thread, drains its own autorelease
 * pool, and returns null / -1 / 0 instead of throwing.
 */
@NativeImageAccess(jni = true)
internal object NativeTaoMacOsClipboardBridge {
    /**
     * True on macOS once the helper dylib is loaded and exports these entry
     * points: a stale dylib without them keeps Compose's AWT clipboard instead
     * of failing on the first paste.
     */
    val isAvailable: Boolean =
        Platform.Current == Platform.MacOS &&
            NativeTaoMacOsDndBridge.isLoaded &&
            try {
                nativeChangeCount()
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            }

    /** Pasteboard types read and written here (`NSPasteboardType*`). */
    const val TYPE_STRING: String = "public.utf8-plain-text"
    const val TYPE_HTML: String = "public.html"
    const val TYPE_RTF: String = "public.rtf"
    const val TYPE_PNG: String = "public.png"
    const val TYPE_TIFF: String = "public.tiff"
    const val TYPE_FILE_URL: String = "public.file-url"

    /** `changeCount`: bumped by every write, from any process. */
    @JvmStatic
    external fun nativeChangeCount(): Long

    /** The types on the pasteboard. Null on failure. */
    @JvmStatic
    external fun nativeTypes(): Array<String>?

    /** `stringForType:` (decodes the text representations). Null when absent. */
    @JvmStatic
    external fun nativeReadString(type: String): String?

    /** `dataForType:` as raw bytes. Null when absent. */
    @JvmStatic
    external fun nativeReadData(type: String): ByteArray?

    /** The `public.tiff` image re-encoded as PNG by AppKit (no ImageIO). Null when absent or undecodable. */
    @JvmStatic
    external fun nativeReadTiffAsPng(): ByteArray?

    /** Every file URL on the pasteboard as an absolute path. Null when there is none. */
    @JvmStatic
    external fun nativeReadFileList(): Array<String>?

    /**
     * Empties the pasteboard and publishes one item per path of [files] (when
     * non-null), with `types[i]` = `data[i]` on the first item, in that order
     * (text types as UTF-8). The `changeCount` of the write, or -1 when
     * nothing was published.
     */
    @JvmStatic
    external fun nativeWrite(
        types: Array<String>,
        data: Array<ByteArray>,
        files: Array<String>?,
    ): Long

    /** Empties the pasteboard; the new `changeCount`, or -1. */
    @JvmStatic
    external fun nativeClear(): Long
}
