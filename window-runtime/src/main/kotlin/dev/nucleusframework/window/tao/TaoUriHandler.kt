package dev.nucleusframework.window.tao

import androidx.compose.ui.platform.UriHandler
import dev.nucleusframework.core.runtime.Platform

/**
 * [UriHandler] of every Tao window and scene, on every OS.
 *
 * Compose Desktop's default `LocalUriHandler` goes through Skiko's
 * `URIManager.openUri` → `java.awt.Desktop.getDesktop().browse(URI)`, which
 * starts the AWT toolkit on the first link click: on Linux XAWT (its own X11
 * connection plus event-pump thread, which deadlocked against the GLX/Tao
 * event loop), on Windows `WToolkit` (a second message-loop thread and a hidden
 * window), on macOS `LWCToolkit` next to Tao's own `NSApplication`. The OS
 * opener is started instead, from a daemon thread so a slow spawn never stalls
 * the Tao main thread: `xdg-open` on Linux, `open` on macOS,
 * `rundll32 url.dll,FileProtocolHandler` on Windows (the shell's own URL
 * handler, without `cmd /c start` and its quoting rules), and `xdg-open` on
 * any other (freedesktop) Unix.
 */
internal object TaoUriHandler : UriHandler {
    override fun openUri(uri: String) {
        val command = openerCommand(Platform.Current, uri)
        Thread(
            {
                runCatching {
                    ProcessBuilder(command)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .start()
                }
            },
            "TaoUriHandler",
        ).apply { isDaemon = true }.start()
    }

    /** The OS command that opens [uri]. */
    internal fun openerCommand(
        platform: Platform,
        uri: String,
    ): List<String> =
        when (platform) {
            Platform.MacOS -> listOf("open", uri)
            Platform.Windows -> listOf("rundll32", "url.dll,FileProtocolHandler", uri)
            Platform.Linux, Platform.Unknown -> listOf("xdg-open", uri)
        }
}
