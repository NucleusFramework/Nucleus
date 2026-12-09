package dev.nucleusframework.mediaplayer.subtitle

import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.browser.window
import kotlinx.coroutines.suspendCancellableCoroutine
import org.w3c.dom.url.URL
import org.w3c.xhr.XMLHttpRequest
import kotlin.coroutines.resume

private val webSubtitleLogger = TaggedLogger("WebSubtitleLoader")

/**
 * Reads a subtitle file over XMLHttpRequest (http, blob, data or a URL relative to the page);
 * empty when it fails. The response is read as text in the `x-user-defined` charset, where each
 * character carries one byte: the same code on both web targets, with no typed array.
 */
internal actual suspend fun loadSubtitleBytes(src: String): ByteArray =
    suspendCancellableCoroutine { continuation ->
        val url =
            if (ABSOLUTE_SCHEMES.any { src.startsWith(it) }) {
                src
            } else {
                runCatching { URL(src, window.location.href).toString() }.getOrDefault(src)
            }
        val xhr = XMLHttpRequest()
        xhr.open("GET", url, true)
        xhr.overrideMimeType("text/plain; charset=x-user-defined")
        xhr.onload = {
            if (xhr.status.toInt() in HTTP_SUCCESS) {
                val text = xhr.responseText
                continuation.resume(ByteArray(text.length) { text[it].code.toByte() })
            } else {
                webSubtitleLogger.e { "Failed to fetch subtitle file $url: ${xhr.status} ${xhr.statusText}" }
                continuation.resume(ByteArray(0))
            }
        }
        xhr.onerror = {
            webSubtitleLogger.e { "Error fetching subtitle file $url" }
            continuation.resume(ByteArray(0))
        }
        continuation.invokeOnCancellation { runCatching { xhr.abort() } }
        xhr.send()
    }

private val ABSOLUTE_SCHEMES = listOf("http:", "https:", "blob:", "data:", "file:")
private val HTTP_SUCCESS = 200..299
