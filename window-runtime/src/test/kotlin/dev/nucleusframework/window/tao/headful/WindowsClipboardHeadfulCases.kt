@file:OptIn(ExperimentalComposeUiApi::class)

package dev.nucleusframework.window.tao.headful

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import dev.nucleusframework.window.tao.clipboard.TaoWindowsAwtClipboard
import dev.nucleusframework.window.tao.clipboard.TaoWindowsClipboard
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsClipboardBridge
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
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * The Win32 clipboard of a Tao window: every format AWT carried (text, image,
 * file list) plus HTML and RTF, in both directions, against other processes
 * rather than against ourselves — .NET's `System.Windows.Forms.Clipboard` in a
 * Windows PowerShell child, and Word over COM for the delay-rendered HTML /
 * RTF a real editor writes and the HTML it pastes.
 *
 * The AWT fallback fails the case if it is consulted, so anything that passes
 * went through the Win32 clipboard and never started the toolkit.
 */
internal object WindowsClipboardHeadfulCases {
    fun all(): List<TaoWindowTestCase> =
        listOf(
            readsForeignText(),
            publishesText(),
            readsForeignHtmlAndRtf(),
            publishesHtmlAndRtf(),
            wordRoundTrip(),
            readsForeignImage(),
            publishesImage(),
            roundTripsFileList(),
        )

    /** Non-BMP characters and right-to-left text: any 8-bit or modified-UTF-8 hop would corrupt them. */
    private const val PROBE = "nucleus-win-clipboard ✅ 🍕 café שלום"
    private const val RTF = "{\\rtf1\\ansi {\\b bold} plain}"
    private val RtfString = DataFlavor("text/rtf; class=java.lang.String")
    private val PngStream = DataFlavor("image/png; class=java.io.InputStream")

    // ── Text ────────────────────────────────────────────────────────────

    private fun readsForeignText(): TaoWindowTestCase =
        windowsCase("Win32 clipboard reads text another process wrote") { clipboard ->
            checkNotNull(peer("[Windows.Forms.Clipboard]::SetText('$PROBE'); 'ok'")) { "peer failed to write" }
            awaitClipboard("the app to read the peer's text") {
                clipboard.getClipEntry()?.read(DataFlavor.stringFlavor) == PROBE
            }
        }

    private fun publishesText(): TaoWindowTestCase =
        windowsCase("Win32 clipboard publishes text to other processes") { clipboard ->
            val written = ClipEntry(StringSelection(PROBE))
            clipboard.setClipEntry(written)
            // Same instance back: what keeps Compose's JVM-local AnnotatedString flavor.
            check(clipboard.getClipEntry() === written) { "expected the published ClipEntry instance back" }
            val seen = peer("[Windows.Forms.Clipboard]::GetText()")
            check(seen == PROBE) { "peer read '$seen', expected '$PROBE'" }
        }

    // ── HTML / RTF ──────────────────────────────────────────────────────

    private fun readsForeignHtmlAndRtf(): TaoWindowTestCase =
        windowsCase("Win32 clipboard reads HTML and RTF another process wrote") { clipboard ->
            // CF_HTML laid out as Chromium writes it: zero-padded offsets, a SourceURL line.
            val script =
                """
                ${'$'}frag = '<b>bold ✅</b> plain'
                ${'$'}pre = "<html>`r`n<body>`r`n<!--StartFragment-->"
                ${'$'}post = "<!--EndFragment-->`r`n</body>`r`n</html>"
                ${'$'}u = New-Object Text.UTF8Encoding ${'$'}false
                ${'$'}tpl = "Version:0.9`r`nStartHTML:{0:D10}`r`nEndHTML:{1:D10}`r`nStartFragment:{2:D10}`r`nEndFragment:{3:D10}`r`nSourceURL:https://example.com/`r`n"
                ${'$'}h = ([string]::Format(${'$'}tpl, 0, 0, 0, 0)).Length
                ${'$'}sf = ${'$'}h + ${'$'}u.GetByteCount(${'$'}pre)
                ${'$'}ef = ${'$'}sf + ${'$'}u.GetByteCount(${'$'}frag)
                ${'$'}eh = ${'$'}ef + ${'$'}u.GetByteCount(${'$'}post)
                ${'$'}cf = [string]::Format(${'$'}tpl, ${'$'}h, ${'$'}eh, ${'$'}sf, ${'$'}ef) + ${'$'}pre + ${'$'}frag + ${'$'}post
                ${'$'}d = New-Object Windows.Forms.DataObject
                ${'$'}d.SetData('HTML Format', (New-Object IO.MemoryStream (,${'$'}u.GetBytes(${'$'}cf))))
                ${'$'}d.SetData('Rich Text Format', '$RTF')
                ${'$'}d.SetData('UnicodeText', 'bold plain')
                [Windows.Forms.Clipboard]::SetDataObject(${'$'}d, ${'$'}true)
                'ok'
                """.trimIndent()
            checkNotNull(peer(script)) { "peer failed to write" }
            awaitClipboard("the app to read the peer's HTML fragment") {
                clipboard.getClipEntry()?.read(DataFlavor.fragmentHtmlFlavor) == "<b>bold ✅</b> plain"
            }
            val entry = checkNotNull(clipboard.getClipEntry())
            val rtf = entry.read(RtfString)
            check(rtf == RTF) { "RTF read as '$rtf'" }
            check(entry.read(DataFlavor.stringFlavor) == "bold plain") { "text alongside the HTML lost" }
            val document = entry.read(DataFlavor.allHtmlFlavor) as? String
            check(document?.startsWith("<html>") == true) { "allHtmlFlavor gave '$document'" }
        }

    private fun publishesHtmlAndRtf(): TaoWindowTestCase =
        windowsCase("Win32 clipboard publishes HTML and RTF to other processes") { clipboard ->
            clipboard.setClipEntry(
                ClipEntry(
                    MapTransferable(
                        DataFlavor.stringFlavor to "bold plain",
                        DataFlavor.fragmentHtmlFlavor to "<b>bold ✅</b> plain",
                        RtfString to RTF,
                    ),
                ),
            )
            // .NET Framework hands back the whole payload, header included, decoded
            // as ANSI although CF_HTML is UTF-8 (Word and Chromium read it as UTF-8,
            // see the Word case): undo that decoding before comparing.
            val html =
                peer(
                    "[Text.Encoding]::UTF8.GetString([Text.Encoding]::Default.GetBytes(" +
                        "[Windows.Forms.Clipboard]::GetText('Html')))",
                )
            check(html != null && "<!--StartFragment--><b>bold ✅</b> plain<!--EndFragment-->" in html) {
                "peer read HTML '$html'"
            }
            val rtf = peer("[Windows.Forms.Clipboard]::GetText('Rtf')")
            check(rtf == RTF) { "peer read RTF '$rtf'" }
            val text = peer("[Windows.Forms.Clipboard]::GetText()")
            check(text == "bold plain") { "peer read text '$text'" }
        }

    /**
     * Word copies (delay-rendered HTML + RTF: what a hand-built payload never
     * exercises) and the app reads it; then the app publishes HTML and Word
     * pastes it as HTML, bold included.
     */
    private fun wordRoundTrip(): TaoWindowTestCase =
        windowsCase("Win32 clipboard round-trips HTML with Word", needsWord = true) { clipboard ->
            val copied =
                peer(
                    """
                    ${'$'}w = New-Object -ComObject Word.Application
                    try {
                      ${'$'}d = ${'$'}w.Documents.Add()
                      ${'$'}d.Range().Text = 'Word bold'
                      ${'$'}d.Range(5, 9).Bold = 1
                      ${'$'}d.Range(0, 9).Copy()
                      ${'$'}d.Close(0)
                    } finally { ${'$'}w.Quit() }
                    'ok'
                    """.trimIndent(),
                )
            check(copied == "ok") { "Word did not copy: $copied" }
            awaitClipboard("the app to read Word's HTML") {
                val html = clipboard.getClipEntry()?.read(DataFlavor.fragmentHtmlFlavor) as? String
                html != null && "bold" in html && BoldMarkup.containsMatchIn(html)
            }
            val entry = checkNotNull(clipboard.getClipEntry())
            val rtf = entry.read(RtfString) as? String
            check(rtf?.startsWith("{\\rtf") == true && "\\b" in rtf) { "Word's RTF read as '${rtf?.take(80)}'" }
            check(entry.read(DataFlavor.stringFlavor) == "Word bold") { "Word's text lost" }

            clipboard.setClipEntry(
                ClipEntry(
                    MapTransferable(
                        DataFlavor.stringFlavor to "Nucleus café strong",
                        DataFlavor.fragmentHtmlFlavor to "Nucleus café <b>strong</b>",
                    ),
                ),
            )
            // wdFormatHTML = 10 forces the HTML format (not the text one). Bold reads -1 / 0.
            val pasted =
                peer(
                    """
                    ${'$'}w = New-Object -ComObject Word.Application
                    try {
                      ${'$'}d = ${'$'}w.Documents.Add()
                      ${'$'}d.Range().PasteSpecial([ref]0, [ref]${'$'}false, [ref]0, [ref]${'$'}false, [ref]10)
                      ${'$'}t = ${'$'}d.Range().Text.Trim()
                      ${'$'}i = ${'$'}t.IndexOf('strong')
                      "${'$'}t|" + ${'$'}d.Range(${'$'}i, ${'$'}i + 6).Bold + '|' + ${'$'}d.Range(0, 7).Bold
                      ${'$'}d.Close(0)
                    } finally { ${'$'}w.Quit() }
                    """.trimIndent(),
                )
            check(pasted == "Nucleus café strong|-1|0") { "Word pasted '$pasted'" }
        }

    private val BoldMarkup = Regex("<b\\b|font-weight:\\s*(bold|700)", RegexOption.IGNORE_CASE)

    // ── Images ──────────────────────────────────────────────────────────

    private fun readsForeignImage(): TaoWindowTestCase =
        windowsCase("Win32 clipboard reads an image another process wrote (CF_DIB)") { clipboard ->
            val script =
                """
                Add-Type -AssemblyName System.Drawing
                ${'$'}b = New-Object Drawing.Bitmap $PROBE_IMAGE_WIDTH, $PROBE_IMAGE_HEIGHT
                ${'$'}b.SetPixel(0, 0, [Drawing.Color]::FromArgb(255, 255, 0, 0))
                [Windows.Forms.Clipboard]::SetImage(${'$'}b)
                'ok'
                """.trimIndent()
            checkNotNull(peer(script)) { "peer failed to write" }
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
        windowsCase("Win32 clipboard publishes an image (PNG + CF_DIBV5) to other processes") { clipboard ->
            val image = BufferedImage(PROBE_IMAGE_WIDTH, PROBE_IMAGE_HEIGHT, BufferedImage.TYPE_INT_ARGB)
            image.setRGB(1, 2, 0xFF00FF00.toInt())
            clipboard.setClipEntry(ClipEntry(MapTransferable(DataFlavor.imageFlavor to image)))
            val seen =
                peer(
                    """
                    ${'$'}i = [Windows.Forms.Clipboard]::GetImage()
                    '{0}x{1}|{2}|{3}' -f ${'$'}i.Width, ${'$'}i.Height, ${'$'}i.GetPixel(1, 2).ToArgb().ToString('X8'), [Windows.Forms.Clipboard]::ContainsData('PNG')
                    """.trimIndent(),
                )
            check(seen == "${PROBE_IMAGE_WIDTH}x$PROBE_IMAGE_HEIGHT|FF00FF00|True") { "peer saw '$seen'" }
        }

    // ── Files ───────────────────────────────────────────────────────────

    private fun roundTripsFileList(): TaoWindowTestCase =
        windowsCase("Win32 clipboard round-trips a file list (CF_HDROP)") { clipboard ->
            val files =
                withContext(Dispatchers.IO) {
                    listOf(File.createTempFile("nucleus-clip-", ".txt"), File.createTempFile("nucleus-clip-é-", ".txt"))
                }
            files.forEach(File::deleteOnExit)
            val script =
                "\$c = New-Object Collections.Specialized.StringCollection; " +
                    files.joinToString("; ") { "[void]\$c.Add('${it.absolutePath}')" } +
                    "; [Windows.Forms.Clipboard]::SetFileDropList(\$c); 'ok'"
            checkNotNull(peer(script)) { "peer failed to write" }
            awaitClipboard("the app to read the peer's file list") {
                val read = clipboard.getClipEntry()?.read(DataFlavor.javaFileListFlavor) as? List<*>
                read?.filterIsInstance<File>()?.map { it.canonicalPath } == files.map { it.canonicalPath }
            }

            val reversed = files.reversed()
            clipboard.setClipEntry(ClipEntry(MapTransferable(DataFlavor.javaFileListFlavor to reversed)))
            val seen = peer("([Windows.Forms.Clipboard]::GetFileDropList() | ForEach-Object { \$_ }) -join '|'")
            check(seen == reversed.joinToString("|") { it.absolutePath }) { "peer saw '$seen'" }
        }

    // ── Harness ─────────────────────────────────────────────────────────

    private fun windowsCase(
        name: String,
        needsWord: Boolean = false,
        driver: suspend TaoWindowTestScope.(Clipboard) -> Unit,
    ): TaoWindowTestCase =
        TaoWindowTestCase(
            name = name,
            timeoutMillis = CASE_TIMEOUT_MILLIS,
            skip = {
                when {
                    !System.getProperty("os.name", "").lowercase().contains("win") -> "Windows only — Win32 clipboard"
                    !NativeTaoWindowsClipboardBridge.isAvailable -> "Win32 clipboard bridge unavailable"
                    needsWord && runProcess("reg", "query", "HKCR\\Word.Application") == null -> "Word not installed"
                    else -> null
                }
            },
            driver = {
                awaitUntil("window mapped") { bounds() != null }
                driver(TaoWindowsClipboard(TaoWindowsAwtClipboard { 0L }, fallback = FailingClipboard))
            },
        )

    /**
     * Runs [script] in Windows PowerShell 5.1 (STA, which the WinForms
     * clipboard requires) with `System.Windows.Forms` loaded. Passed as
     * `-EncodedCommand` so non-ASCII survives the command line; stdout comes
     * back as UTF-8, trimmed. Null when the script failed.
     */
    private suspend fun peer(script: String): String? =
        withContext(Dispatchers.IO) {
            val full =
                "\$ErrorActionPreference = 'Stop'; [Console]::OutputEncoding = New-Object Text.UTF8Encoding \$false; " +
                    "Add-Type -AssemblyName System.Windows.Forms\n$script"
            val encoded = Base64.getEncoder().encodeToString(full.toByteArray(Charsets.UTF_16LE))
            runProcess("powershell.exe", "-NoProfile", "-NonInteractive", "-Sta", "-EncodedCommand", encoded)
                ?.toString(Charsets.UTF_8)
                ?.trim()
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
    ) {
        val deadline = System.currentTimeMillis() + CLIPBOARD_TIMEOUT_MILLIS
        while (!predicate()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $description" }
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
