package dev.nucleusframework.mediaplayer

/**
 * A picture of the video ([MediaPlaybackState.captureFrame]): the frame on screen, at the video's
 * own size.
 *
 * @param width in pixels.
 * @param height in pixels.
 * @param pixels `width × height` pixels, row by row from the top, each `0xAARRGGBB`.
 */
public class VideoFrame(
    public val width: Int,
    public val height: Int,
    public val pixels: IntArray,
) {
    init {
        require(width > 0 && height > 0 && pixels.size == width * height) {
            "a ${width}x$height frame of ${pixels.size} pixels"
        }
    }

    override fun toString(): String = "VideoFrame(${width}x$height)"
}
