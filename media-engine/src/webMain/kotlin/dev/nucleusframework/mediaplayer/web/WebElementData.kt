package dev.nucleusframework.mediaplayer.web

import dev.nucleusframework.mediaplayer.MediaDataSource
import org.w3c.dom.HTMLVideoElement
import kotlin.js.JsAny

// What the web engine reads off the element and the app's data sources, outside the engine.

/** All of [source]'s bytes (an unsized one read to its end). */
internal suspend fun readWhole(source: MediaDataSource): ByteArray {
    var bytes = ByteArray(if (source.size >= 0) source.size.toInt() else DATA_CHUNK)
    var done = 0
    var n = 1
    while (n > 0 && !(done == bytes.size && source.size >= 0)) {
        if (done == bytes.size) bytes = bytes.copyOf(bytes.size * 2)
        n = source.read(done.toLong(), bytes, done, bytes.size - done)
        if (n > 0) done += n
    }
    return if (done == bytes.size) bytes else bytes.copyOf(done)
}

private const val DATA_CHUNK = 1 shl 20
private const val BYTE_MASK = 0xFF

/** An object URL of a blob holding [bytes]. */
internal fun blobUrlOf(bytes: ByteArray): String =
    latin1BlobUrl(CharArray(bytes.size) { (bytes[it].toInt() and BYTE_MASK).toChar() }.concatToString())

@Suppress("UnusedParameter") // read by the JavaScript body
private fun latin1BlobUrl(data: String): String =
    js(
        """(function () {
            var a = new Uint8Array(data.length);
            for (var i = 0; i < data.length; i++) a[i] = data.charCodeAt(i);
            return URL.createObjectURL(new Blob([a]));
        })()""",
    )

/** [video]'s frame as RGBA bytes (a `Uint8ClampedArray`), or null when the canvas is tainted. */
@Suppress("UnusedParameter") // read by the JavaScript body
internal fun framePixels(
    video: HTMLVideoElement,
    width: Int,
    height: Int,
): JsAny? =
    js(
        """(function () {
            try {
                var c = document.createElement('canvas');
                c.width = width; c.height = height;
                var g = c.getContext('2d', { willReadFrequently: true });
                g.drawImage(video, 0, 0, width, height);
                return g.getImageData(0, 0, width, height).data;
            } catch (e) { return null; }
        })()""",
    )

/** Pixel [i] of RGBA [data] as 0xAARRGGBB. */
@Suppress("UnusedParameter") // read by the JavaScript body
internal fun argbAt(
    data: JsAny,
    i: Int,
): Int = js("((data[i*4+3] << 24) | (data[i*4] << 16) | (data[i*4+1] << 8) | data[i*4+2])")

/** The browser's text for the element's error (the codec Chrome failed on, …), or empty. */
@Suppress("UnusedParameter") // read by the JavaScript body
internal fun mediaErrorMessage(video: HTMLVideoElement): String = js("(video.error && video.error.message) || ''")
