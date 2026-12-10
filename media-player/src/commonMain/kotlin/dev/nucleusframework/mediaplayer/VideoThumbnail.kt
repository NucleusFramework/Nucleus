package dev.nucleusframework.mediaplayer

import androidx.compose.ui.graphics.ImageBitmap
import dev.nucleusframework.mediaplayer.subtitle.SubtitleBitmap
import dev.nucleusframework.mediaplayer.subtitle.toImageBitmap

/**
 * The frame of [uri] containing [positionMs] (the frame a paused player would show there), scaled
 * to fit [maxSize] × [maxSize] with its aspect ratio, decoded apart from any player (seek-bar
 * previews, chapter pictures); [headers] go with its HTTP requests. Null when the media cannot be
 * read. Android: `MediaMetadataRetriever`. Windows: a Media Foundation source reader. The web: a
 * `<video>` element of its own drawn into a canvas (files the element plays, not HLS or DASH;
 * cross-origin media needs CORS). macOS and iOS: `AVAssetImageGenerator` with no time tolerance.
 */
public expect suspend fun loadVideoThumbnail(
    uri: String,
    positionMs: Long,
    maxSize: Int = DEFAULT_THUMBNAIL_SIZE,
    headers: Map<String, String> = emptyMap(),
): ImageBitmap?

/** The default bound of [loadVideoThumbnail]'s longer side, in pixels. */
public const val DEFAULT_THUMBNAIL_SIZE: Int = 320

/** [width] × [height] scaled to fit [maxSize] × [maxSize], never up, at least 1 × 1. */
internal fun fitThumbnail(
    width: Int,
    height: Int,
    maxSize: Int,
): Pair<Int, Int> {
    val scale = minOf(1.0, maxSize.toDouble() / maxOf(width, height))
    return maxOf(1, kotlin.math.round(width * scale).toInt()) to maxOf(1, kotlin.math.round(height * scale).toInt())
}

/**
 * The frame the player shows now, at the video's size, as an [ImageBitmap] (a screenshot); null
 * without a picture. See [MediaPlaybackState.captureFrame] for the pixels themselves.
 */
public suspend fun VideoPlayerState.captureFrame(): ImageBitmap? =
    playback.captureFrame()?.let { SubtitleBitmap(it.width, it.height, it.pixels).toImageBitmap() }
