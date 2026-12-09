package dev.nucleusframework.window.tao.ffi

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

private const val LIBRARY_NAME = "nucleus_tao_linux_clipboard"

/**
 * JNI bridge to `linux/nucleus_tao_linux_clipboard.c`. Reads and writes the
 * GTK `CLIPBOARD` selection of the default display, i.e. the clipboard of
 * whichever GDK backend the Tao window actually runs on (Wayland or X11) —
 * unlike `java.awt.Toolkit.getSystemClipboard()`, which is always X11 on
 * Linux. See issue #582.
 *
 * Format-agnostic, like the Win32 and NSPasteboard bridges: a write publishes
 * the text targets plus any number of (MIME target, bytes) pairs as one
 * selection, a read returns the target list, the text, the raw bytes of one
 * target, an image as PNG or the URI list. The codecs are Kotlin
 * (`TaoLinuxClipboardFormats.kt`).
 *
 * Payloads cross the boundary as **byte arrays**: `GetStringUTFChars`
 * produces modified UTF-8, which mangles every non-BMP character (emoji), and
 * images are binary to begin with. Target lists and URI lists are
 * newline-separated UTF-8.
 *
 * Threading: every entry point but [nativeOwnedGeneration] must run on the GTK
 * main thread (= Tao event-loop thread = Compose's `Dispatchers.Main`).
 */
@Suppress("TooManyFunctions")
@NativeImageAccess(jni = true)
internal object NativeTaoLinuxClipboardBridge {
    val isLoaded: Boolean =
        NativeLibraryLoader.load(
            LIBRARY_NAME,
            NativeTaoLinuxClipboardBridge::class.java,
        )

    /**
     * True when GTK is loadable and a default `GdkDisplay` exists, i.e. when
     * the clipboard entry points below can do anything. False in a headless
     * process, on non-Linux, and when the helper library is missing.
     */
    val isAvailable: Boolean
        get() = isLoaded && nativeIsAvailable()

    /**
     * Receives the payload of an asynchronous read. Null = the clipboard has
     * nothing in that format. Implement with a named class rather than a
     * lambda: the native side resolves `onBytes` on the object's concrete
     * class, which has to be declared in `reachability-metadata.json` for
     * native-image.
     */
    interface BytesCallback {
        /** Called once, on the GTK main thread. */
        @NativeImageAccess(jni = true)
        fun onBytes(bytes: ByteArray?)
    }

    @JvmStatic
    external fun nativeIsAvailable(): Boolean

    // ── Write ───────────────────────────────────────────────────────────

    /**
     * Takes the selection with every target at once: GTK's text targets
     * (UTF8_STRING, STRING, text/plain…, converted by GTK) when [textUtf8] is
     * not null, then each of [targets] served as the matching raw [blobs].
     * Returns the write's serial (> 0), or 0 when nothing was published.
     */
    @JvmStatic
    external fun nativeWrite(
        textUtf8: ByteArray?,
        targets: Array<String>,
        blobs: Array<ByteArray>,
    ): Long

    /**
     * The serial [nativeWrite] returned while that write still owns the
     * selection, 0 once another client took it or it was cleared. Any thread.
     */
    @JvmStatic
    external fun nativeOwnedGeneration(): Long

    /** Drops our ownership of the selection; no-op when another app owns it. */
    @JvmStatic
    external fun nativeClear()

    // ── Asynchronous reads ──────────────────────────────────────────────
    // Each invokes [callback] exactly once from the GTK main loop — possibly
    // *synchronously*, when this process owns the selection. A false return
    // means the request never reached GTK and the callback will not fire.

    /** The MIME / atom names the selection advertises, newline-separated. */
    @JvmStatic
    external fun nativeRequestTargetsUtf8(callback: BytesCallback): Boolean

    /** The best text target, converted to UTF-8 by GTK. */
    @JvmStatic
    external fun nativeRequestTextUtf8(callback: BytesCallback): Boolean

    /** The raw bytes of [target] (`text/html`, `text/rtf`, `image/png`…). */
    @JvmStatic
    external fun nativeRequestContents(
        target: String,
        callback: BytesCallback,
    ): Boolean

    /** Whatever image the clipboard holds, re-encoded to PNG by GdkPixbuf. */
    @JvmStatic
    external fun nativeRequestImagePng(callback: BytesCallback): Boolean

    /** `text/uri-list`, newline-separated. */
    @JvmStatic
    external fun nativeRequestUriListUtf8(callback: BytesCallback): Boolean

    // ── Synchronous reads ───────────────────────────────────────────────
    // GTK spins a nested main loop until the owner answers. Only legal on the
    // GTK main thread, and only for callers that cannot suspend.

    @JvmStatic
    external fun nativeWaitForTargetsUtf8(): ByteArray?

    @JvmStatic
    external fun nativeWaitForTextUtf8(): ByteArray?

    @JvmStatic
    external fun nativeWaitForContents(target: String): ByteArray?

    @JvmStatic
    external fun nativeWaitForImagePng(): ByteArray?

    @JvmStatic
    external fun nativeWaitForUriListUtf8(): ByteArray?
}
