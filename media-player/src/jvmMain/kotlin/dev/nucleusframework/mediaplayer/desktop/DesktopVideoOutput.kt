package dev.nucleusframework.mediaplayer.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.nucleusframework.window.tao.TextureViewController
import dev.nucleusframework.window.tao.TextureViewSource
import java.io.File
import java.net.URI

/**
 * A desktop session's video: the GPU texture it decodes into, composited by window-runtime's
 * `TextureView` with no CPU copy. [source] changes when the engine reallocates its texture (a new
 * video size); [controller] is signalled once per decoded frame, from the engine's thread.
 */
internal class DesktopVideoOutput {
    var source: TextureViewSource? by mutableStateOf(null)
    val controller: TextureViewController = TextureViewController()
}

private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]+:")

/**
 * The form a desktop engine opens: URLs as they are, file paths and `file:` URIs (any of the
 * `file:/p`, `file://p`, `file:///p` shapes) as an absolute local path. A one-letter "scheme" is a
 * Windows drive letter, not a scheme.
 */
internal fun toEngineUri(uri: String): String {
    if (uri.startsWith("file:", ignoreCase = true)) {
        return runCatching { File(URI(uri.replace(" ", "%20"))).absolutePath }.getOrElse {
            val path = uri.removePrefix("file:").trimStart('/')
            File(if (File.separator == "/") "/$path" else path).absolutePath
        }
    }
    return if (SCHEME.containsMatchIn(uri)) uri else File(uri).absolutePath
}
