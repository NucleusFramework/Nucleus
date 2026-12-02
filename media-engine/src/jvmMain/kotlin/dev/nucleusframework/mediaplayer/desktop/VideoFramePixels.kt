package dev.nucleusframework.mediaplayer.desktop

import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.linux.LinuxMediaBridge
import dev.nucleusframework.mediaplayer.macos.MacMediaBridge
import dev.nucleusframework.mediaplayer.windows.WindowsMediaBridge

/** One decoded video frame: [width] × [height] ARGB pixels, row by row. */
@InternalMediaPlayerApi
public class VideoFramePixels(
    public val width: Int,
    public val height: Int,
    public val argb: IntArray,
)

/**
 * The frame of [uri] containing [positionMs], decoded on the calling thread (blocking: call it off
 * the main thread), with [headers] on its HTTP requests; null when it cannot be read or the
 * platform has no frame decoder of ours.
 */
@InternalMediaPlayerApi
public fun decodeVideoFrame(
    uri: String,
    positionMs: Long,
    headers: Map<String, String> = emptyMap(),
): VideoFramePixels? {
    val os = System.getProperty("os.name").orEmpty()
    val source =
        dev.nucleusframework.mediaplayer.MediaDownloads
            .storedUri(uri) ?: HeaderProxy.uriFor(uri, headers)
    val out =
        when {
            os.startsWith("Windows") && WindowsMediaBridge.isLoaded ->
                WindowsMediaBridge.nThumbnail(toEngineUri(source), positionMs)
            os.startsWith(
                "Mac",
            ) &&
                MacMediaBridge.isLoaded -> MacMediaBridge.nThumbnail(toEngineUri(source), positionMs)
            os.startsWith("Linux") && LinuxMediaBridge.isLoaded ->
                LinuxMediaBridge.nThumbnail(toEngineUri(source), positionMs)
            else -> null
        } ?: return null
    if (out.size < 2) return null
    val w = out[0]
    val h = out[1]
    if (w <= 0 || h <= 0 || out.size != 2 + w * h) return null
    return VideoFramePixels(w, h, out.copyOfRange(2, out.size))
}
