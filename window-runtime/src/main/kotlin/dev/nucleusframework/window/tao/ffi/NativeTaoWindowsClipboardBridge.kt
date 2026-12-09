package dev.nucleusframework.window.tao.ffi

import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

/**
 * JNI bridge to the Win32 clipboard (`platform/windows/clipboard.rs`, over the
 * `clipboard-win` crate), so a Tao app never starts the AWT toolkit on copy /
 * paste. The symbols live in `nucleus_tao`, which [NativeTaoBridge] loads.
 *
 * Format-agnostic on purpose: formats cross as raw bytes, and every codec
 * (UTF-16 text, CF_HTML, RTF, PNG, CF_DIBV5) is Kotlin
 * (`TaoWindowsClipboardFormats.kt`). Only CF_HDROP is typed natively.
 *
 * `owner` is the HWND passed to `OpenClipboard` (it becomes the clipboard owner
 * on a write); 0 opens it for no window. Every entry point opens and closes the
 * clipboard itself, from any thread, and returns null / false / 0 instead of
 * throwing when the clipboard is unavailable (held open by another process for
 * more than ~50 ms, or no window-station access).
 */
@NativeImageAccess(jni = true)
internal object NativeTaoWindowsClipboardBridge {
    /**
     * True on Windows once `nucleus_tao` is loaded (initialising this object
     * loads it first) and exports these entry points: a stale DLL without them
     * keeps Compose's AWT clipboard instead of failing on the first paste.
     */
    val isAvailable: Boolean =
        Platform.Current == Platform.Windows &&
            NativeTaoBridge.isLoaded &&
            try {
                nativeSequenceNumber()
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            }

    /** Standard formats (`winuser.h`). */
    const val CF_DIB: Int = 8
    const val CF_UNICODETEXT: Int = 13
    const val CF_HDROP: Int = 15
    const val CF_DIBV5: Int = 17

    /** `GetClipboardSequenceNumber`: bumped by every write, from any process. 0 without access. */
    @JvmStatic
    external fun nativeSequenceNumber(): Int

    /** `RegisterClipboardFormatW`; 0 on failure. */
    @JvmStatic
    external fun nativeRegisterFormat(name: String): Int

    /** Every format on the clipboard, owner's order first, synthesized ones after. Null when it cannot be opened. */
    @JvmStatic
    external fun nativeAvailableFormats(owner: Long): IntArray?

    /** Raw bytes of [format], possibly padded past the payload (`GlobalSize`). Null when absent. */
    @JvmStatic
    external fun nativeReadRaw(
        owner: Long,
        format: Int,
    ): ByteArray?

    /** CF_HDROP as NUL-separated absolute paths. Null when absent. */
    @JvmStatic
    external fun nativeReadFileList(owner: Long): String?

    /**
     * Empties the clipboard and publishes CF_HDROP from the NUL-separated
     * [files] (when non-null), then `formats[i]` = `data[i]`, in that order.
     * True only when every format was set.
     */
    @JvmStatic
    external fun nativeWrite(
        owner: Long,
        formats: IntArray,
        data: Array<ByteArray>,
        files: String?,
    ): Boolean

    /** Empties the clipboard. */
    @JvmStatic
    external fun nativeClear(owner: Long): Boolean
}
