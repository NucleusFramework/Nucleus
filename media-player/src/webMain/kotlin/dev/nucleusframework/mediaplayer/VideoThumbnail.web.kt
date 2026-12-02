@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.mediaplayer

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import kotlin.coroutines.resume
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

/** Decodes the frame of [uri] containing [positionMs]: see the common declaration. */
public actual suspend fun loadVideoThumbnail(
    uri: String,
    positionMs: Long,
    maxSize: Int,
    headers: Map<String, String>,
): ImageBitmap? {
    val stream = uri.substringBefore('#').substringBefore('?')
    if (stream.endsWith(".m3u8", true) || stream.endsWith(".mpd", true)) return null
    return suspendCancellableCoroutine { continuation ->
        grabFrame(
            uri,
            positionMs.coerceAtLeast(0) / MS_PER_S,
            maxSize,
            headers.entries.joinToString("\n") { "${it.key}\t${it.value}" },
        ) { width, height, data ->
            if (!continuation.isActive) return@grabFrame
            continuation.resume(
                if (data == null || width <= 0 || height <= 0) {
                    null
                } else {
                    // Already scaled by the canvas: one pixel per call out of the RGBA bytes.
                    val argb = IntArray(width * height) { pixelOf(data, it) }
                    argbThumbnail(width, height, argb, maxSize)
                },
            )
        }
    }
}

/**
 * Decodes [url] in a `<video>` of its own (never in the page), seeks it to [seconds] and draws the
 * frame shown there into a canvas fitted to [maxSize]: [done] gets its size and RGBA bytes, or
 * zeros and null when the media cannot be read. [headers] ("name<TAB>value" lines) fetch the file
 * first, an element sending none of ours.
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun grabFrame(
    url: String,
    seconds: Double,
    maxSize: Int,
    headers: String,
    done: (Int, Int, JsAny?) -> Unit,
): Unit =
    js(
        """(function () {
            var v = document.createElement('video');
            v.muted = true;
            v.preload = 'auto';
            v.crossOrigin = 'anonymous';
            var blob = null;
            var finished = false;
            var finish = function (w, h, data) {
                if (finished) return;
                finished = true;
                v.removeAttribute('src');
                v.load();
                if (blob) URL.revokeObjectURL(blob);
                done(w, h, data);
            };
            v.addEventListener('error', function () { finish(0, 0, null); });
            v.addEventListener('loadeddata', function () {
                v.addEventListener('seeked', function () {
                    var vw = v.videoWidth, vh = v.videoHeight;
                    if (!vw || !vh) { finish(0, 0, null); return; }
                    var s = Math.min(1, maxSize / Math.max(vw, vh));
                    var w = Math.max(1, Math.round(vw * s)), h = Math.max(1, Math.round(vh * s));
                    var c = document.createElement('canvas');
                    c.width = w;
                    c.height = h;
                    var g = c.getContext('2d');
                    g.drawImage(v, 0, 0, w, h);
                    try { finish(w, h, g.getImageData(0, 0, w, h).data); } catch (e) { finish(0, 0, null); }
                }, { once: true });
                v.currentTime = Math.min(seconds, v.duration || seconds);
            }, { once: true });
            if (!headers) { v.src = url; return; }
            var init = { headers: {} };
            headers.split('\n').forEach(function (line) {
                var i = line.indexOf('\t');
                if (i > 0) init.headers[line.substring(0, i)] = line.substring(i + 1);
            });
            fetch(url, init).then(function (r) {
                if (!r.ok) throw new Error(String(r.status));
                return r.blob();
            }).then(function (b) { blob = URL.createObjectURL(b); v.src = blob; }, function () { finish(0, 0, null); });
        })()""",
    )

/** Pixel [index] of RGBA bytes [data], as ARGB. */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun pixelOf(
    data: JsAny,
    index: Int,
): Int = js("(0xFF << 24) | (data[index * 4] << 16) | (data[index * 4 + 1] << 8) | data[index * 4 + 2]")

/** [argb] ([width] × [height], row by row) scaled to fit [maxSize] with linear sampling. */
@Suppress("MagicNumber") // the byte offsets and masks of a BGRA pixel
internal fun argbThumbnail(
    width: Int,
    height: Int,
    argb: IntArray,
    maxSize: Int,
): ImageBitmap {
    val bytes = ByteArray(width * height * 4)
    for (i in argb.indices) {
        val p = argb[i]
        bytes[i * 4] = (p and 0xFF).toByte() // B
        bytes[i * 4 + 1] = (p shr 8 and 0xFF).toByte() // G
        bytes[i * 4 + 2] = (p shr 16 and 0xFF).toByte() // R
        bytes[i * 4 + 3] = 0xFF.toByte()
    }
    val source =
        Image.makeRaster(
            ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE),
            bytes,
            width * 4,
        )
    val (w, h) = fitThumbnail(width, height, maxSize)
    if (w == width && h == height) return source.toComposeImageBitmap()
    val surface = Surface.makeRasterN32Premul(w, h)
    surface.canvas.drawImageRect(
        source,
        Rect.makeWH(width.toFloat(), height.toFloat()),
        Rect.makeWH(w.toFloat(), h.toFloat()),
        SamplingMode.LINEAR,
        null,
        true,
    )
    return surface.makeImageSnapshot().toComposeImageBitmap()
}

private const val MS_PER_S = 1_000.0
