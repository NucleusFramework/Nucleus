@file:OptIn(ExperimentalComposeUiApi::class)
@file:Suppress("DEPRECATION")

package dev.nucleusframework.window.tao.headful

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import dev.nucleusframework.window.tao.clipboard.TaoLinuxAwtClipboard
import dev.nucleusframework.window.tao.clipboard.TaoNativeClipboard
import dev.nucleusframework.window.tao.clipboard.TaoNativeClipboardManager
import dev.nucleusframework.window.tao.ffi.NativeTaoLinuxClipboardBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import java.awt.datatransfer.Clipboard as AwtClipboard

/**
 * The GTK selection of a Tao window on X11: every format AWT carried (text,
 * image, file list) plus HTML and RTF, in both directions, against another
 * process rather than against ourselves — a GTK 3 client in a Python child
 * (PyGObject) that owns the selection through `gtk_selection_owner_set` +
 * `selection-get` (offering exactly the targets a case lists, raw) and reads it
 * with `gtk_clipboard_wait_for_*`.
 *
 * X11 only: an X11 selection needs no keyboard focus, so the peer can own and
 * read it from the background, which a Wayland client cannot (the #582 cases
 * in [ClipboardHeadfulCases] cover Wayland with `wl-copy` / `wl-paste`). The
 * peer runs with `GDK_BACKEND=x11` on the app's display: Xvfb, or XWayland
 * with `NUCLEUS_TAO_LINUX_RENDERER=x11`.
 *
 * The AWT fallback fails the case if it is consulted, so anything that passes
 * went through GTK and never started the toolkit.
 */
internal object LinuxClipboardHeadfulCases {
    fun all(): List<TaoWindowTestCase> =
        listOf(
            readsForeignText(),
            publishesText(),
            readsForeignHtmlAndRtf(),
            readsUtf16Html(),
            publishesHtmlAndRtf(),
            readsForeignImage(),
            readsForeignBmpThroughGdkPixbuf(),
            publishesImage(),
            roundTripsFileList(),
            keepsTheEntryWhileItOwnsTheSelection(),
            blockingReadsOnTheGtkThread(),
        )

    /** Non-BMP characters and right-to-left text: any 8-bit or modified-UTF-8 hop would corrupt them. */
    private const val PROBE = "nucleus-linux-clipboard ✅ 🍕 café שלום"
    private const val RTF = "{\\rtf1\\ansi {\\b bold} plain}"
    private const val CHROMIUM_META = "<meta http-equiv=\"content-type\" content=\"text/html; charset=utf-8\">"
    private val RtfString = DataFlavor("text/rtf; class=java.lang.String")
    private val PngStream = DataFlavor("image/png; class=java.io.InputStream")

    // ── Text ────────────────────────────────────────────────────────────

    private fun readsForeignText(): TaoWindowTestCase =
        linuxCase("GTK clipboard reads text another process wrote") { clipboard ->
            ownedByPeer(text = PROBE) {
                awaitClipboard("the app to read the peer's text") {
                    clipboard.getClipEntry()?.read(DataFlavor.stringFlavor) == PROBE
                }
            }
        }

    private fun publishesText(): TaoWindowTestCase =
        linuxCase("GTK clipboard publishes text to other processes") { clipboard ->
            val written = ClipEntry(StringSelection(PROBE))
            clipboard.setClipEntry(written)
            // Same instance back: what keeps Compose's JVM-local AnnotatedString flavor.
            check(clipboard.getClipEntry() === written) { "expected the published ClipEntry instance back" }
            val seen = peerRead()
            check(seen.text == PROBE) { "peer read '${seen.text}', expected '$PROBE'" }
            check("UTF8_STRING" in seen.targets && "text/plain;charset=utf-8" in seen.targets) {
                "text targets missing: ${seen.targets}"
            }
        }

    // ── HTML / RTF ──────────────────────────────────────────────────────

    private fun readsForeignHtmlAndRtf(): TaoWindowTestCase =
        linuxCase("GTK clipboard reads HTML and RTF another process wrote (Chromium's layout)") { clipboard ->
            val html =
                "$CHROMIUM_META<html><body><!--StartFragment--><b>bold ✅</b> plain<!--EndFragment--></body></html>"
            ownedByPeer(
                text = "bold plain",
                targets = mapOf("text/html" to html.toByteArray(), "text/rtf" to RTF.toByteArray()),
            ) {
                awaitClipboard("the app to read the peer's HTML fragment") {
                    clipboard.getClipEntry()?.read(DataFlavor.fragmentHtmlFlavor) == "<b>bold ✅</b> plain"
                }
                val entry = checkNotNull(clipboard.getClipEntry())
                val rtf = entry.read(RtfString)
                check(rtf == RTF) { "RTF read as '$rtf'" }
                check(entry.read(DataFlavor.stringFlavor) == "bold plain") { "text alongside the HTML lost" }
                val document = entry.read(DataFlavor.allHtmlFlavor)
                check(document == html) { "allHtmlFlavor gave '$document'" }
            }
        }

    /** Firefox wrote `text/html` as UTF-16 with a BOM for years; Chromium still reads it. */
    private fun readsUtf16Html(): TaoWindowTestCase =
        linuxCase("GTK clipboard reads UTF-16 HTML with a BOM") { clipboard ->
            val html = "<b>אבג ✅</b>"
            val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + html.toByteArray(Charsets.UTF_16LE)
            ownedByPeer(targets = mapOf("text/html" to utf16)) {
                awaitClipboard("the app to decode the UTF-16 HTML") {
                    clipboard.getClipEntry()?.read(DataFlavor.fragmentHtmlFlavor) == html
                }
            }
        }

    private fun publishesHtmlAndRtf(): TaoWindowTestCase =
        linuxCase("GTK clipboard publishes text, HTML and RTF as one selection") { clipboard ->
            clipboard.setClipEntry(
                ClipEntry(
                    MapTransferable(
                        DataFlavor.stringFlavor to "bold plain",
                        DataFlavor.fragmentHtmlFlavor to "<b>bold ✅</b> plain",
                        RtfString to RTF,
                    ),
                ),
            )
            val seen = peerRead("text/html", "text/rtf", "application/rtf")
            // Declared UTF-8 with Chromium's exact prefix, which Chromium strips again on paste.
            val html = seen.data["text/html"]?.toString(Charsets.UTF_8)
            check(html == "$CHROMIUM_META<b>bold ✅</b> plain") { "peer read HTML '$html'" }
            check(seen.data["text/rtf"]?.toString(Charsets.ISO_8859_1) == RTF) { "peer read text/rtf ${seen.data}" }
            check(seen.data["application/rtf"]?.toString(Charsets.ISO_8859_1) == RTF) { "application/rtf missing" }
            check(seen.text == "bold plain") { "peer read text '${seen.text}'" }
        }

    // ── Images ──────────────────────────────────────────────────────────

    private fun readsForeignImage(): TaoWindowTestCase =
        linuxCase("GTK clipboard reads an image another process wrote (PNG)") { clipboard ->
            ownedByPeer(targets = mapOf("image/png" to encode(probeImage(), "png"))) {
                awaitProbeImage(clipboard)
                val png = (clipboard.getClipEntry()?.read(PngStream) as? InputStream)?.use { it.readBytes() }
                check(png != null && png.size > 8 && png[1] == 'P'.code.toByte() && png[2] == 'N'.code.toByte()) {
                    "the image/png stream is not a PNG"
                }
            }
        }

    /** No `image/png` on offer: GdkPixbuf converts whatever image target there is. */
    private fun readsForeignBmpThroughGdkPixbuf(): TaoWindowTestCase =
        linuxCase("GTK clipboard reads an image offered only as image/bmp") { clipboard ->
            ownedByPeer(targets = mapOf("image/bmp" to encode(probeImage(), "bmp"))) {
                awaitProbeImage(clipboard)
            }
        }

    private fun publishesImage(): TaoWindowTestCase =
        linuxCase("GTK clipboard publishes an image (image/png) to other processes") { clipboard ->
            val image = BufferedImage(PROBE_IMAGE_WIDTH, PROBE_IMAGE_HEIGHT, BufferedImage.TYPE_INT_ARGB)
            image.setRGB(1, 2, 0xFF00FF00.toInt())
            clipboard.setClipEntry(ClipEntry(MapTransferable(DataFlavor.imageFlavor to image)))
            val png = checkNotNull(peerRead("image/png").data["image/png"]) { "peer got no image/png" }
            val decoded = checkNotNull(ImageIO.read(ByteArrayInputStream(png))) { "peer's bytes are not a PNG" }
            check(decoded.width == PROBE_IMAGE_WIDTH && decoded.height == PROBE_IMAGE_HEIGHT) {
                "peer saw ${decoded.width}x${decoded.height}"
            }
            check(
                decoded.getRGB(1, 2) == 0xFF00FF00.toInt(),
            ) { "pixel (1, 2) = ${Integer.toHexString(decoded.getRGB(1, 2))}" }
            check(decoded.getRGB(0, 0) ushr 24 == 0) { "alpha lost" }
        }

    // ── Files ───────────────────────────────────────────────────────────

    private fun roundTripsFileList(): TaoWindowTestCase =
        linuxCase("GTK clipboard round-trips a file list (text/uri-list, gnome-copied-files)") { clipboard ->
            val files =
                withContext(Dispatchers.IO) {
                    listOf(File.createTempFile("nucleus-clip-", ".txt"), File.createTempFile("nucleus clip é-", ".txt"))
                }
            files.forEach(File::deleteOnExit)
            val uriList = files.joinToString("") { it.toPath().toUri().toString() + "\r\n" }
            ownedByPeer(targets = mapOf("text/uri-list" to uriList.toByteArray())) {
                awaitClipboard("the app to read the peer's file list") {
                    val read = clipboard.getClipEntry()?.read(DataFlavor.javaFileListFlavor) as? List<*>
                    read?.filterIsInstance<File>()?.map { it.canonicalPath } == files.map { it.canonicalPath }
                }
            }

            val reversed = files.reversed()
            clipboard.setClipEntry(ClipEntry(MapTransferable(DataFlavor.javaFileListFlavor to reversed)))
            val seen = peerRead("text/uri-list", "x-special/gnome-copied-files")
            val uris = reversed.map { it.toPath().toUri().toString() }
            val published = seen.data["text/uri-list"]?.toString(Charsets.UTF_8)
            check(published == uris.joinToString("") { "$it\r\n" }) { "peer read text/uri-list '$published'" }
            val gnome = seen.data["x-special/gnome-copied-files"]?.toString(Charsets.UTF_8)
            check(gnome == (listOf("copy") + uris).joinToString("\n")) { "peer read gnome-copied-files '$gnome'" }
        }

    // ── Ownership and the blocking API ──────────────────────────────────

    /**
     * Our entry comes back as the same instance while we own the selection, and
     * `lostOwnership` fires once another client takes it.
     */
    private fun keepsTheEntryWhileItOwnsTheSelection(): TaoWindowTestCase =
        linuxCase("GTK clipboard hands back our entry until another process takes the selection") { _ ->
            val native = TaoLinuxAwtClipboard()
            val lost = AtomicInteger()
            val contents = StringSelection(PROBE)
            withContext(Dispatchers.IO) {
                native.setContents(
                    contents,
                    object : ClipboardOwner {
                        override fun lostOwnership(
                            clipboard: AwtClipboard,
                            transferable: Transferable,
                        ) {
                            lost.incrementAndGet()
                        }
                    },
                )
            }
            check(native.readContents() === contents) { "expected our Transferable back while we own the selection" }
            ownedByPeer(text = "taken") {
                awaitClipboard("the app to see the peer's selection") {
                    native.readContents()?.let { it.read(DataFlavor.stringFlavor) } == "taken"
                }
                check(lost.get() == 1) { "lostOwnership delivered ${lost.get()} times" }
            }
        }

    /**
     * Foundation's paste enablement and the deprecated `ClipboardManager` read
     * synchronously on the Tao thread, where GTK spins a nested main loop
     * (`gtk_clipboard_wait_for_*`) until the peer answers.
     */
    private fun blockingReadsOnTheGtkThread(): TaoWindowTestCase =
        linuxCase("GTK clipboard serves blocking reads on the Tao thread (nested main loop)") { _ ->
            val native = TaoLinuxAwtClipboard()
            val manager: ClipboardManager = TaoNativeClipboardManager(native, FailingClipboardManager)
            ownedByPeer(text = PROBE, targets = mapOf("text/html" to "<i>x</i>".toByteArray())) {
                awaitClipboard("a blocking read on the Tao thread to see the peer's text") {
                    withContext(Dispatchers.Main) { manager.getText()?.text } == PROBE
                }
                val html =
                    withContext(Dispatchers.Main) {
                        native.isDataFlavorAvailable(DataFlavor.fragmentHtmlFlavor) to
                            native.getData(DataFlavor.fragmentHtmlFlavor)
                    }
                check(html == (true to "<i>x</i>")) { "blocking HTML read gave $html" }
            }
            withContext(Dispatchers.Main) { manager.setText(AnnotatedString("from the manager")) }
            check(peerRead().text == "from the manager") { "the manager's write did not reach the peer" }
        }

    // ── Harness ─────────────────────────────────────────────────────────

    private fun linuxCase(
        name: String,
        driver: suspend TaoWindowTestScope.(Clipboard) -> Unit,
    ): TaoWindowTestCase =
        TaoWindowTestCase(
            name = name,
            timeoutMillis = CASE_TIMEOUT_MILLIS,
            skip = ::skipReason,
            driver = {
                awaitUntil("window mapped") { bounds() != null }
                driver(TaoNativeClipboard(TaoLinuxAwtClipboard(), fallback = FailingClipboard))
            },
        )

    private fun skipReason(): String? {
        val os = System.getProperty("os.name", "").lowercase()
        if (os.contains("win") || os.contains("mac") || os.contains("darwin")) return "Linux only — GTK clipboard"
        if (!NativeTaoLinuxClipboardBridge.isAvailable) return "GTK clipboard unavailable"
        val forcedX11 =
            System.getenv("NUCLEUS_TAO_LINUX_RENDERER").orEmpty().equals("x11", ignoreCase = true) ||
                System.getenv("GDK_BACKEND").orEmpty().equals("x11", ignoreCase = true)
        // GDK falls back to `wayland-0` when WAYLAND_DISPLAY is unset, so an
        // Xvfb run inside a desktop session still puts the app on Wayland.
        val waylandSocket = System.getenv("XDG_RUNTIME_DIR")?.let { File(it, "wayland-0").exists() } == true
        if (!forcedX11 && (!System.getenv("WAYLAND_DISPLAY").isNullOrBlank() || waylandSocket)) {
            return "app on Wayland: the GTK peer needs focus there (see ClipboardHeadfulCases)"
        }
        if (System.getenv("DISPLAY").isNullOrBlank()) return "no X display"
        val probe =
            runProcess(PYTHON, "-c", "import gi; gi.require_version('Gtk', '3.0'); from gi.repository import Gtk")
        return if (probe == null) "$PYTHON with PyGObject (GTK 3) not available" else null
    }

    private class PeerRead(
        val targets: List<String>,
        val text: String?,
        val data: Map<String, ByteArray>,
    )

    /**
     * Runs [block] while the peer owns the selection with [text] (GTK's text
     * targets) and [targets] (served raw), then lets it go.
     */
    private suspend fun ownedByPeer(
        text: String? = null,
        targets: Map<String, ByteArray> = emptyMap(),
        block: suspend () -> Unit,
    ) {
        val spec =
            buildString {
                append("{\"text\":")
                append(if (text == null) "null" else "\"${b64(text.toByteArray())}\"")
                append(",\"targets\":[")
                append(targets.entries.joinToString(",") { (name, bytes) -> "[\"$name\",\"${b64(bytes)}\"]" })
                append("]}")
            }
        val process = withContext(Dispatchers.IO) { startPeer("write", spec) }
        try {
            val ready = withContext(Dispatchers.IO) { process.inputStream.bufferedReader().readLine() }
            check(ready == "ok") { "peer failed to take the selection: $ready" }
            block()
        } finally {
            process.destroy()
            withContext(Dispatchers.IO) { process.waitFor(PEER_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        }
    }

    /**
     * What the peer sees: the targets, `gtk_clipboard_wait_for_text`, and the
     * raw bytes of [targets]. Lines of `name base64`, the first two being
     * `TARGETS` and `TEXT`.
     */
    private suspend fun peerRead(vararg targets: String): PeerRead =
        withContext(Dispatchers.IO) {
            val process = startPeer("read", targets.joinToString(" "))
            val lines = process.inputStream.bufferedReader().readLines()
            check(process.waitFor(PEER_TIMEOUT_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0) {
                "peer read failed: $lines"
            }
            val values =
                lines.associate {
                    it.substringBefore(' ') to
                        Base64.getDecoder().decode(it.substringAfter(' ', ""))
                }
            PeerRead(
                targets =
                    values["TARGETS"]
                        ?.toString(
                            Charsets.UTF_8,
                        )?.split('\n')
                        ?.filter { it.isNotEmpty() }
                        .orEmpty(),
                text = values["TEXT"]?.takeIf { it.isNotEmpty() }?.toString(Charsets.UTF_8),
                data = values.filterKeys { it != "TARGETS" && it != "TEXT" },
            )
        }

    private fun startPeer(
        mode: String,
        argument: String,
    ): Process {
        val script = File.createTempFile("nucleus-clip-peer-", ".py")
        script.deleteOnExit()
        script.writeText(PEER_SCRIPT)
        return ProcessBuilder(PYTHON, "-I", script.absolutePath, mode, argument)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .apply { environment()["GDK_BACKEND"] = "x11" }
            .start()
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    /**
     * The peer. `write`: owns `CLIPBOARD` with an invisible widget and serves
     * each target from `selection-get` until another client takes it (or a
     * minute passes), after printing `ok`. `read`: prints the targets, the text
     * and the raw bytes of each requested target.
     */
    private val PEER_SCRIPT =
        """
        import base64, json, sys
        import gi
        gi.require_version('Gtk', '3.0'); gi.require_version('Gdk', '3.0')
        from gi.repository import Gdk, GLib, Gtk
        CLIPBOARD = Gdk.Atom.intern('CLIPBOARD', False)
        TEXT = ['UTF8_STRING', 'STRING', 'TEXT', 'text/plain;charset=utf-8', 'text/plain']
        def out(name, data):
            print(name, base64.b64encode(data).decode(), flush=True)
        if sys.argv[1] == 'read':
            cb = Gtk.Clipboard.get(CLIPBOARD)
            ok, atoms = cb.wait_for_targets()
            out('TARGETS', '\n'.join(a.name() for a in (atoms if ok else [])).encode())
            text = cb.wait_for_text()
            out('TEXT', text.encode() if text is not None else b'')
            for name in sys.argv[2].split():
                sd = cb.wait_for_contents(Gdk.Atom.intern(name, False))
                if sd is not None and sd.get_length() >= 0:
                    out(name, sd.get_data())
        else:
            spec = json.loads(sys.argv[2])
            text = base64.b64decode(spec['text']).decode() if spec['text'] is not None else None
            targets = [(t, None) for t in (TEXT if text is not None else [])]
            targets += [(name, base64.b64decode(data)) for name, data in spec['targets']]
            widget = Gtk.Invisible()
            if not Gtk.selection_owner_set(widget, CLIPBOARD, Gdk.CURRENT_TIME):
                print('refused', flush=True); sys.exit(1)
            for info, (name, _) in enumerate(targets):
                Gtk.selection_add_target(widget, CLIPBOARD, Gdk.Atom.intern(name, False), info)
            def get(_widget, sd, info, _time):
                data = targets[info][1]
                if data is None:
                    sd.set_text(text, -1)
                else:
                    sd.set(sd.get_target(), 8, data)
            widget.connect('selection-get', get)
            widget.connect('selection-clear-event', lambda *_: Gtk.main_quit())
            GLib.timeout_add_seconds(60, Gtk.main_quit)
            print('ok', flush=True)
            Gtk.main()
        """.trimIndent()

    private suspend fun awaitProbeImage(clipboard: Clipboard) {
        awaitClipboard("the app to read the peer's image") {
            val image = clipboard.getClipEntry()?.read(DataFlavor.imageFlavor) as? BufferedImage
            image != null &&
                image.width == PROBE_IMAGE_WIDTH &&
                image.height == PROBE_IMAGE_HEIGHT &&
                image.getRGB(0, 0) and 0xFFFFFF == 0xFF0000
        }
    }

    private fun probeImage(): BufferedImage =
        BufferedImage(
            PROBE_IMAGE_WIDTH,
            PROBE_IMAGE_HEIGHT,
            BufferedImage.TYPE_INT_RGB,
        ).also { it.setRGB(0, 0, 0xFF0000) }

    private fun encode(
        image: BufferedImage,
        format: String,
    ): ByteArray =
        ByteArrayOutputStream()
            .also {
                check(ImageIO.write(image, format, it)) { "no $format writer" }
            }.toByteArray()

    private fun runProcess(vararg command: String): ByteArray? =
        runCatching {
            val process = ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            process.outputStream.close()
            val output = process.inputStream.use { it.readBytes() }
            if (!process.waitFor(PEER_TIMEOUT_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) null else output
        }.getOrNull()

    private suspend fun awaitClipboard(
        description: String,
        predicate: suspend () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + CLIPBOARD_TIMEOUT_MILLIS
        while (!predicate()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $description" }
            delay(POLL_MILLIS)
        }
    }

    /** Reads a flavor off the entry, off the Tao thread like Compose's own reads. */
    private suspend fun ClipEntry.read(flavor: DataFlavor): Any? = (nativeClipEntry as? Transferable)?.read(flavor)

    private suspend fun Transferable.read(flavor: DataFlavor): Any? =
        withContext(Dispatchers.IO) {
            runCatching { if (isDataFlavorSupported(flavor)) getTransferData(flavor) else null }.getOrNull()
        }

    /** Any consultation of the AWT fallback means the native path silently gave up. */
    private object FailingClipboard : Clipboard {
        override suspend fun getClipEntry(): ClipEntry? = error("fell back to the AWT clipboard")

        override suspend fun setClipEntry(clipEntry: ClipEntry?) = error("fell back to the AWT clipboard")
    }

    private object FailingClipboardManager : ClipboardManager {
        override fun getText(): AnnotatedString? = error("fell back to the AWT clipboard")

        override fun setText(annotatedString: AnnotatedString) = error("fell back to the AWT clipboard")
    }

    private class MapTransferable(
        vararg entries: Pair<DataFlavor, Any>,
    ) : Transferable {
        private val data = entries.toMap()

        override fun getTransferDataFlavors(): Array<DataFlavor> = data.keys.toTypedArray()

        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor in data

        override fun getTransferData(flavor: DataFlavor): Any = data[flavor] ?: throw UnsupportedFlavorException(flavor)
    }

    /** The system interpreter: PyGObject comes from the distribution, not from a pyenv / venv. */
    private const val PYTHON = "/usr/bin/python3"
    private const val PROBE_IMAGE_WIDTH = 32
    private const val PROBE_IMAGE_HEIGHT = 16
    private const val PEER_TIMEOUT_SECONDS = 30L
    private const val CASE_TIMEOUT_MILLIS = 120_000L
    private const val CLIPBOARD_TIMEOUT_MILLIS = 10_000L
    private const val POLL_MILLIS = 100L
}
