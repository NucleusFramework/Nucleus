@file:OptIn(ExperimentalComposeUiApi::class)

package dev.nucleusframework.window.tao.headful

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import dev.nucleusframework.window.tao.clipboard.TaoMacOsAwtClipboard
import dev.nucleusframework.window.tao.clipboard.TaoNativeClipboard
import dev.nucleusframework.window.tao.ffi.NativeTaoMacOsClipboardBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.File
import java.io.InputStream
import java.text.Normalizer
import java.util.concurrent.TimeUnit

/**
 * The NSPasteboard of a Tao window: every format AWT carried (text, image,
 * file list) plus HTML and RTF, in both directions, against another process
 * rather than against ourselves — AppKit driven from `osascript -l JavaScript`,
 * including the Cocoa text system (`NSAttributedString`) writing what a text
 * view copies and reading the HTML / RTF we publish, bold included.
 *
 * The AWT fallback fails the case if it is consulted, so anything that passes
 * went through NSPasteboard and never started the toolkit.
 */
internal object MacOsClipboardHeadfulCases {
    fun all(): List<TaoWindowTestCase> =
        listOf(
            readsForeignText(),
            publishesText(),
            readsForeignHtmlAndRtf(),
            publishesHtmlAndRtf(),
            cocoaTextRoundTrip(),
            readsForeignImage(),
            publishesImage(),
            roundTripsFileList(),
        )

    /** Non-BMP characters and right-to-left text: any 8-bit or modified-UTF-8 hop would corrupt them. */
    private const val PROBE = "nucleus-mac-clipboard ✅ 🍕 café שלום"
    private const val RTF = "{\\rtf1\\ansi {\\b bold} plain}"
    private val RtfString = DataFlavor("text/rtf; class=java.lang.String")
    private val PngStream = DataFlavor("image/png; class=java.io.InputStream")

    // ── Text ────────────────────────────────────────────────────────────

    private fun readsForeignText(): TaoWindowTestCase =
        macCase("NSPasteboard reads text another process wrote") { clipboard ->
            check(peer("pb.clearContents; pb.setStringForType(${js(PROBE)}, $.NSPasteboardTypeString); 'ok'") == "ok") {
                "peer failed to write"
            }
            awaitClipboard("the app to read the peer's text") {
                clipboard.getClipEntry()?.read(DataFlavor.stringFlavor) == PROBE
            }
        }

    private fun publishesText(): TaoWindowTestCase =
        macCase("NSPasteboard publishes text to other processes") { clipboard ->
            val written = ClipEntry(StringSelection(PROBE))
            clipboard.setClipEntry(written)
            // Same instance back: what keeps Compose's JVM-local AnnotatedString flavor.
            check(clipboard.getClipEntry() === written) { "expected the published ClipEntry instance back" }
            val seen = peer("ObjC.unwrap(pb.stringForType($.NSPasteboardTypeString))")
            check(seen == PROBE) { "peer read '$seen', expected '$PROBE'" }
        }

    // ── HTML / RTF ──────────────────────────────────────────────────────

    private fun readsForeignHtmlAndRtf(): TaoWindowTestCase =
        macCase("NSPasteboard reads HTML and RTF another process wrote") { clipboard ->
            val html = "<html><body><!--StartFragment--><b>bold ✅</b> plain<!--EndFragment--></body></html>"
            val script =
                """
                pb.clearContents;
                pb.setStringForType(${js(html)}, $.NSPasteboardTypeHTML);
                pb.setStringForType(${js(RTF)}, $.NSPasteboardTypeRTF);
                pb.setStringForType('bold plain', $.NSPasteboardTypeString);
                'ok'
                """.trimIndent()
            check(peer(script) == "ok") { "peer failed to write" }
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

    private fun publishesHtmlAndRtf(): TaoWindowTestCase =
        macCase("NSPasteboard publishes HTML and RTF to other processes") { clipboard ->
            clipboard.setClipEntry(
                ClipEntry(
                    MapTransferable(
                        DataFlavor.stringFlavor to "bold plain",
                        DataFlavor.fragmentHtmlFlavor to "<b>bold ✅</b> plain",
                        RtfString to RTF,
                    ),
                ),
            )
            val html = peer("ObjC.unwrap(pb.stringForType($.NSPasteboardTypeHTML))")
            // Declared UTF-8, as Chromium writes it: Cocoa's HTML import reads Latin-1 otherwise.
            check(html == "<meta charset='utf-8'><b>bold ✅</b> plain") { "peer read HTML '$html'" }
            val rtf = peer("ObjC.unwrap(pb.stringForType($.NSPasteboardTypeRTF))")
            check(rtf == RTF) { "peer read RTF '$rtf'" }
            val text = peer("ObjC.unwrap(pb.stringForType($.NSPasteboardTypeString))")
            check(text == "bold plain") { "peer read text '$text'" }
        }

    /**
     * The Cocoa text system copies (an attributed string written the way a text
     * view writes it: RTF, RTFD, text) and the app reads the RTF; then the app
     * publishes HTML and `NSAttributedString` reads it back, bold included.
     */
    private fun cocoaTextRoundTrip(): TaoWindowTestCase =
        macCase("NSPasteboard round-trips rich text with the Cocoa text system") { clipboard ->
            val copied =
                peer(
                    """
                    var s = $.NSMutableAttributedString.new;
                    s.mutableString.setString('Cocoa bold');
                    s.addAttributeValueRange($.NSFontAttributeName, $.NSFont.boldSystemFontOfSize(12), $.NSMakeRange(6, 4));
                    pb.clearContents;
                    pb.writeObjects($([s])) ? 'ok' : 'refused'
                    """.trimIndent(),
                )
            check(copied == "ok") { "Cocoa text did not copy: $copied" }
            awaitClipboard("the app to read Cocoa's RTF") {
                val rtf = clipboard.getClipEntry()?.read(RtfString) as? String
                rtf != null && rtf.startsWith("{\\rtf") && "\\b" in rtf
            }
            val text = checkNotNull(clipboard.getClipEntry()).read(DataFlavor.stringFlavor)
            check(text == "Cocoa bold") { "Cocoa's text read as '$text'" }

            clipboard.setClipEntry(
                ClipEntry(
                    MapTransferable(
                        DataFlavor.stringFlavor to "Nucleus café strong",
                        DataFlavor.fragmentHtmlFlavor to "Nucleus café <b>strong</b>",
                    ),
                ),
            )
            // NSAttributedString picks the richest type it reads (here HTML, through WebKit).
            val pasted =
                peer(
                    """
                    var a = pb.readObjectsForClassesOptions($([$.NSAttributedString]), $({})).objectAtIndex(0);
                    var t = ObjC.unwrap(a.string).trim();
                    function bold(i) {
                      var f = a.attributeAtIndexEffectiveRange($.NSFontAttributeName, i, null);
                      return ($.NSFontManager.sharedFontManager.traitsOfFont(f) & $.NSBoldFontMask) != 0;
                    }
                    t + '|' + bold(t.indexOf('strong')) + '|' + bold(0)
                    """.trimIndent(),
                )
            check(pasted == "Nucleus café strong|true|false") { "Cocoa pasted '$pasted'" }
        }

    // ── Images ──────────────────────────────────────────────────────────

    private fun readsForeignImage(): TaoWindowTestCase =
        macCase("NSPasteboard reads an image another process wrote (TIFF)") { clipboard ->
            val script =
                """
                var r = $.NSBitmapImageRep.alloc.initWithBitmapDataPlanesPixelsWidePixelsHighBitsPerSampleSamplesPerPixelHasAlphaIsPlanarColorSpaceNameBytesPerRowBitsPerPixel(
                  null, $PROBE_IMAGE_WIDTH, $PROBE_IMAGE_HEIGHT, 8, 4, true, false, $.NSDeviceRGBColorSpace, 0, 0);
                r.setColorAtXY($.NSColor.colorWithDeviceRedGreenBlueAlpha(1, 0, 0, 1), 0, 0);
                pb.clearContents;
                pb.setDataForType(r.TIFFRepresentation, $.NSPasteboardTypeTIFF) ? 'ok' : 'refused'
                """.trimIndent()
            check(peer(script) == "ok") { "peer failed to write" }
            awaitClipboard("the app to read the peer's image") {
                val image = clipboard.getClipEntry()?.read(DataFlavor.imageFlavor) as? BufferedImage
                image != null &&
                    image.width == PROBE_IMAGE_WIDTH &&
                    image.height == PROBE_IMAGE_HEIGHT &&
                    image.getRGB(0, 0) and 0xFFFFFF == 0xFF0000
            }
            val png = (clipboard.getClipEntry()?.read(PngStream) as? InputStream)?.use { it.readBytes() }
            check(png != null && png.size > 8 && png[1] == 'P'.code.toByte() && png[2] == 'N'.code.toByte()) {
                "the image/png stream is not a PNG"
            }
        }

    private fun publishesImage(): TaoWindowTestCase =
        macCase("NSPasteboard publishes an image (PNG + TIFF) to other processes") { clipboard ->
            val image = BufferedImage(PROBE_IMAGE_WIDTH, PROBE_IMAGE_HEIGHT, BufferedImage.TYPE_INT_ARGB)
            image.setRGB(1, 2, 0xFF00FF00.toInt())
            clipboard.setClipEntry(ClipEntry(MapTransferable(DataFlavor.imageFlavor to image)))
            val seen =
                peer(
                    """
                    function probe(type) {
                      var r = $.NSBitmapImageRep.imageRepWithData(pb.dataForType(type));
                      var c = r.colorAtXY(1, 2);
                      return r.pixelsWide + 'x' + r.pixelsHigh + ':' +
                        Math.round(c.redComponent * 255) + ',' + Math.round(c.greenComponent * 255) + ',' +
                        Math.round(c.blueComponent * 255) + ',' + Math.round(c.alphaComponent * 255) + ':' +
                        Math.round(r.colorAtXY(0, 0).alphaComponent * 255);
                    }
                    probe($.NSPasteboardTypePNG) + '|' + probe($.NSPasteboardTypeTIFF)
                    """.trimIndent(),
                )
            val expected = "${PROBE_IMAGE_WIDTH}x$PROBE_IMAGE_HEIGHT:0,255,0,255:0"
            check(seen == "$expected|$expected") { "peer saw '$seen'" }
        }

    // ── Files ───────────────────────────────────────────────────────────

    private fun roundTripsFileList(): TaoWindowTestCase =
        macCase("NSPasteboard round-trips a file list (file URLs)") { clipboard ->
            val files =
                withContext(Dispatchers.IO) {
                    listOf(File.createTempFile("nucleus-clip-", ".txt"), File.createTempFile("nucleus-clip-é-", ".txt"))
                }
            files.forEach(File::deleteOnExit)
            val urls = files.joinToString(", ") { "$.NSURL.fileURLWithPath(${js(it.absolutePath)})" }
            check(peer("pb.clearContents; pb.writeObjects($([$urls])) ? 'ok' : 'refused'") == "ok") {
                "peer failed to write"
            }
            var lastRead: Any? = null
            awaitClipboard({ "the app to read the peer's file list (last read: $lastRead)" }) {
                val read = clipboard.getClipEntry()?.read(DataFlavor.javaFileListFlavor) as? List<*>
                lastRead = read
                read?.filterIsInstance<File>()?.map { it.canonicalPath } == files.map { it.canonicalPath }
            }

            val reversed = files.reversed()
            clipboard.setClipEntry(ClipEntry(MapTransferable(DataFlavor.javaFileListFlavor to reversed)))
            val seen =
                peer(
                    """
                    var u = pb.readObjectsForClassesOptions($([$.NSURL]), $({}));
                    var out = [];
                    for (var i = 0; i < u.count; i++) out.push(ObjC.unwrap(u.objectAtIndex(i).path));
                    out.join('|')
                    """.trimIndent(),
                )
            // NSURL hands paths back decomposed (NFD); the JDK's are NFC.
            val seenPaths = seen?.split('|')?.map { File(Normalizer.normalize(it, Normalizer.Form.NFC)).canonicalPath }
            check(seenPaths == reversed.map { it.canonicalPath }) { "peer saw '$seen'" }
        }

    // ── Harness ─────────────────────────────────────────────────────────

    private fun macCase(
        name: String,
        driver: suspend TaoWindowTestScope.(Clipboard) -> Unit,
    ): TaoWindowTestCase =
        TaoWindowTestCase(
            name = name,
            timeoutMillis = CASE_TIMEOUT_MILLIS,
            skip = {
                when {
                    !System.getProperty("os.name", "").lowercase().contains("mac") -> "macOS only — NSPasteboard"
                    !NativeTaoMacOsClipboardBridge.isAvailable -> "NSPasteboard bridge unavailable"
                    else -> null
                }
            },
            driver = {
                awaitUntil("window mapped") { bounds() != null }
                driver(TaoNativeClipboard(TaoMacOsAwtClipboard(), fallback = FailingClipboard))
            },
        )

    /**
     * Runs [script] in `osascript -l JavaScript` with AppKit imported and `pb`
     * bound to the general pasteboard; the value of its last expression comes
     * back as UTF-8 text, trimmed. The script goes through a UTF-8 file so
     * non-ASCII survives. Null when the script failed.
     */
    private suspend fun peer(script: String): String? =
        withContext(Dispatchers.IO) {
            val file = File.createTempFile("nucleus-clip-peer-", ".js")
            try {
                file.writeText("ObjC.import('AppKit');\nvar pb = $.NSPasteboard.generalPasteboard;\n$script\n")
                runProcess("osascript", "-l", "JavaScript", file.absolutePath)?.toString(Charsets.UTF_8)?.trim()
            } finally {
                file.delete()
            }
        }

    /** [value] as a JavaScript string literal. */
    private fun js(value: String): String =
        buildString {
            append('\'')
            for (c in value) {
                when (c) {
                    '\\' -> append("\\\\")
                    '\'' -> append("\\'")
                    '\n' -> append("\\n")
                    else -> append(c)
                }
            }
            append('\'')
        }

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
    ) = awaitClipboard({ description }, predicate)

    private suspend fun awaitClipboard(
        description: () -> String,
        predicate: suspend () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + CLIPBOARD_TIMEOUT_MILLIS
        while (!predicate()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for ${description()}" }
            delay(POLL_MILLIS)
        }
    }

    /** Reads a flavor off the entry, off the Tao thread like Compose's own reads. */
    private suspend fun ClipEntry.read(flavor: DataFlavor): Any? {
        val transferable = nativeClipEntry as? Transferable ?: return null
        return withContext(Dispatchers.IO) {
            runCatching {
                if (transferable.isDataFlavorSupported(flavor)) transferable.getTransferData(flavor) else null
            }.getOrNull()
        }
    }

    /** Any consultation of the AWT fallback means the native path silently gave up. */
    private object FailingClipboard : Clipboard {
        override suspend fun getClipEntry(): ClipEntry? = error("fell back to the AWT clipboard")

        override suspend fun setClipEntry(clipEntry: ClipEntry?) = error("fell back to the AWT clipboard")
    }

    private class MapTransferable(
        vararg entries: Pair<DataFlavor, Any>,
    ) : Transferable {
        private val data = entries.toMap()

        override fun getTransferDataFlavors(): Array<DataFlavor> = data.keys.toTypedArray()

        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor in data

        override fun getTransferData(flavor: DataFlavor): Any = data[flavor] ?: throw UnsupportedFlavorException(flavor)
    }

    private const val PROBE_IMAGE_WIDTH = 32
    private const val PROBE_IMAGE_HEIGHT = 16
    private const val PEER_TIMEOUT_SECONDS = 60L
    private const val CASE_TIMEOUT_MILLIS = 120_000L
    private const val CLIPBOARD_TIMEOUT_MILLIS = 10_000L
    private const val POLL_MILLIS = 100L
}
