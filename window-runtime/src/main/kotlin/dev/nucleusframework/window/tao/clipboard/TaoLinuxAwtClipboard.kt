package dev.nucleusframework.window.tao.clipboard

import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
import dev.nucleusframework.window.tao.ffi.NativeTaoLinuxClipboardBridge
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.Transferable
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.coroutines.resume

/**
 * The GTK `CLIPBOARD` selection as a `java.awt.datatransfer.Clipboard` (see
 * [TaoNativeAwtClipboard] for why a `Clipboard` subclass), for the Tao backend
 * on Linux.
 *
 * GTK rather than AWT for two reasons. AWT's clipboard is X11-only, while a
 * Tao window is a GTK window on whichever GDK backend the session provides: on
 * Wayland the two disagree (KWin publishes the Wayland selection to XWayland
 * only while an X11 window is active, so paste found nothing; with no XWayland
 * at all the call is headless), which is #582. And `Toolkit.getSystemClipboard()`
 * starts `XToolkit` and its threads, which a Tao app must never do (see
 * `docs/internals/awt-toolkit-free.md`).
 *
 * Text, HTML, RTF, images and file lists are written as **one** selection
 * (`LinuxClipboardPayload`) and read back as AWT's flavors
 * ([TaoLinuxClipboardTransferable]). GTK is only touched on its own thread
 * (the Tao event loop, `Dispatchers.Main`):
 *
 * - the suspending [readContents] / [write] / [clearContents], used by
 *   Compose's `Clipboard`, hop there and wait on GTK's asynchronous requests;
 * - the blocking `Clipboard` methods (foundation's paste enablement, the
 *   deprecated `ClipboardManager`, app code) use GTK's `wait_*` calls on that
 *   thread, which spin a nested main loop until the owner answers, and hop to
 *   it with the asynchronous requests from any other thread.
 *
 * Nothing here is `@Synchronized`, unlike the Win32 and NSPasteboard ones: a
 * caller holding the monitor while it waits on the GTK thread would deadlock
 * with that thread entering it. All the state is either GTK's own (touched on
 * one thread) or [ownership], which is thread-safe.
 */
internal class TaoLinuxAwtClipboard : TaoNativeAwtClipboard() {
    override fun getContents(requestor: Any?): Transferable? =
        if (isGtkThread) {
            snapshot(
                generation = bridge.nativeOwnedGeneration(),
                targets = { bridge.nativeWaitForTargetsUtf8() },
                text = { bridge.nativeWaitForTextUtf8() },
            )
        } else {
            runBlocking { readContents() }
        }

    override suspend fun readContents(): Transferable? {
        val generation = bridge.nativeOwnedGeneration()
        ownership.published(generation)?.let { return it }
        return withContext(Dispatchers.Main) {
            snapshotAsync(generation)
        }
    }

    override fun setContents(
        contents: Transferable?,
        owner: ClipboardOwner?,
    ) {
        if (contents == null) {
            clear()
        } else if (!publish(contents, owner)) {
            logger.log(Level.FINE, "Transferable carries no format the GTK clipboard is written with here")
        }
    }

    override fun publish(
        contents: Transferable,
        owner: ClipboardOwner?,
    ): Boolean {
        val payload = ClipboardPayload.from(contents) ?: return false
        onPublished(onGtkThread { LinuxClipboardPayload.publish(payload) }, contents, owner)
        return true
    }

    override suspend fun write(contents: Transferable): Boolean {
        // Reading a foreign transferable may block (it can pull the data from
        // another process), hence IO rather than the GTK thread.
        val payload = withContext(Dispatchers.IO) { ClipboardPayload.from(contents) } ?: return false
        onPublished(withContext(Dispatchers.Main) { LinuxClipboardPayload.publish(payload) }, contents, null)
        return true
    }

    override fun clear() {
        onGtkThread { bridge.nativeClear() }
        ownership.onCleared()
    }

    override suspend fun clearContents() {
        withContext(Dispatchers.Main) { bridge.nativeClear() }
        ownership.onCleared()
    }

    private fun onPublished(
        serial: Long,
        contents: Transferable,
        owner: ClipboardOwner?,
    ) {
        if (serial > 0) {
            ownership.onPublished(this, serial, contents, owner)
        } else {
            logger.log(Level.FINE, "GTK refused the selection; clipboard left unchanged")
        }
    }

    /** Runs on the GTK thread: the async requests resume there, possibly synchronously. */
    private suspend fun snapshotAsync(generation: Long): Transferable? {
        val targets = request(bridge::nativeRequestTargetsUtf8)
        val textAdvertised = parseTargets(targets).any(LinuxClipboardTargets::isText)
        val text = if (textAdvertised) request(bridge::nativeRequestTextUtf8) else null
        return snapshot(generation, { targets }, { text })
    }

    private inline fun snapshot(
        generation: Long,
        targets: () -> ByteArray?,
        text: () -> ByteArray?,
    ): Transferable? {
        ownership.published(generation)?.let { return it }
        val advertised = parseTargets(targets())
        if (advertised.isEmpty()) return null
        val textUtf8 = if (advertised.any(LinuxClipboardTargets::isText)) text() else null
        // Listing the targets and fetching the text are two round-trips, so
        // the selection can change hands in between: the transferable only
        // exposes what it actually got.
        val transferable =
            TaoLinuxClipboardTransferable(generation, advertised, textUtf8?.toString(Charsets.UTF_8), Fetcher)
        return if (transferable.isEmpty) null else transferable
    }

    /**
     * Blocking reads for [TaoLinuxClipboardTransferable]'s lazy flavors, which
     * are read from whatever thread calls `getTransferData`.
     */
    private object Fetcher : TaoLinuxClipboardTransferable.Fetcher {
        override fun contents(target: String): ByteArray? =
            blockingRead(
                sync = { bridge.nativeWaitForContents(target) },
                async = { request { callback -> bridge.nativeRequestContents(target, callback) } },
            )

        override fun imagePng(): ByteArray? =
            blockingRead(
                sync = { bridge.nativeWaitForImagePng() },
                async = { request(bridge::nativeRequestImagePng) },
            )

        override fun uriList(): String? =
            blockingRead(
                sync = { bridge.nativeWaitForUriListUtf8() },
                async = { request(bridge::nativeRequestUriListUtf8) },
            )?.toString(Charsets.UTF_8)

        override fun ownedGeneration(): Long = bridge.nativeOwnedGeneration()
    }

    /**
     * Named class rather than a lambda so there is a single, GraalVM-declarable
     * implementation of [NativeTaoLinuxClipboardBridge.BytesCallback] — the
     * native side looks `onBytes` up on the concrete class.
     */
    private class ResumeOnBytes(
        private val continuation: CancellableContinuation<ByteArray?>,
    ) : NativeTaoLinuxClipboardBridge.BytesCallback {
        @NativeImageAccess(jni = true)
        override fun onBytes(bytes: ByteArray?) {
            // Resuming an already-cancelled continuation is a no-op, so a
            // caller that gave up while GTK was fetching is not an error.
            continuation.resume(bytes)
        }
    }

    private companion object {
        val logger: Logger = Logger.getLogger(TaoLinuxAwtClipboard::class.java.name)
        val bridge = NativeTaoLinuxClipboardBridge

        /** One per process: GTK serves one `CLIPBOARD` selection per display. */
        val ownership = TaoClipboardOwnership()

        val isGtkThread: Boolean get() = Thread.currentThread() === TaoMainDispatcher.taoMainThread

        /**
         * What the selection advertises, minus the housekeeping atoms every
         * selection carries: a selection reduced to them is an empty one.
         */
        fun parseTargets(utf8: ByteArray?): Set<String> =
            utf8
                ?.toString(Charsets.UTF_8)
                ?.split('\n')
                ?.filter { it.isNotEmpty() && it !in LinuxClipboardTargets.HOUSEKEEPING }
                ?.toSet()
                .orEmpty()

        /**
         * Suspends on one of GTK's asynchronous requests, on the GTK thread.
         * The callback may fire *synchronously* when this process owns the
         * selection, which [suspendCancellableCoroutine] handles; a request GTK
         * never accepted resumes with null instead of hanging the caller.
         */
        suspend fun request(start: (NativeTaoLinuxClipboardBridge.BytesCallback) -> Boolean): ByteArray? =
            suspendCancellableCoroutine { continuation ->
                if (!start(ResumeOnBytes(continuation))) continuation.resume(null)
            }

        /** [block] on the GTK thread, from it or from any other. */
        fun <T> onGtkThread(block: () -> T): T = if (isGtkThread) block() else runBlocking(Dispatchers.Main) { block() }

        /**
         * On the GTK thread the nested-main-loop `wait_*` calls are the only
         * legal option; elsewhere the asynchronous request is driven there
         * while the caller blocks.
         */
        fun <T> blockingRead(
            sync: () -> T,
            async: suspend () -> T,
        ): T = if (isGtkThread) sync() else runBlocking(Dispatchers.Main) { async() }
    }
}

/**
 * Every target of a [ClipboardPayload] the selection is written with, in one
 * `gtk_clipboard_set_with_data`:
 *
 * - text through GTK's text targets (UTF8_STRING, STRING, text/plain…);
 * - an image as `image/png` (what Chromium, Firefox, GIMP and LibreOffice read);
 * - HTML as `text/html`, UTF-8 declared by a `<meta>` (see [encodeLinuxHtml]);
 * - RTF as `text/rtf` and `application/rtf`;
 * - files as `text/uri-list` and `x-special/gnome-copied-files`.
 */
internal object LinuxClipboardPayload {
    /** The serial of the write, or 0 when GTK refused it. On the GTK thread. */
    fun publish(payload: ClipboardPayload): Long {
        val targets = ArrayList<String>()
        val blobs = ArrayList<ByteArray>()

        fun add(
            target: String,
            bytes: ByteArray?,
        ) {
            if (bytes != null) {
                targets += target
                blobs += bytes
            }
        }
        add(LinuxClipboardTargets.PNG, payload.png)
        add(LinuxClipboardTargets.HTML, payload.html?.let(::encodeLinuxHtml))
        val rtf = payload.rtf?.let(::trimAtNul)
        add(LinuxClipboardTargets.RTF[0], rtf)
        add(LinuxClipboardTargets.RTF[1], rtf)
        if (payload.files.isNotEmpty()) {
            add(LinuxClipboardTargets.URI_LIST, encodeUriList(payload.files))
            add(LinuxClipboardTargets.GNOME_COPIED_FILES, encodeGnomeCopiedFiles(payload.files))
        }
        return NativeTaoLinuxClipboardBridge.nativeWrite(
            payload.text?.toByteArray(Charsets.UTF_8),
            targets.toTypedArray(),
            blobs.toTypedArray(),
        )
    }
}
