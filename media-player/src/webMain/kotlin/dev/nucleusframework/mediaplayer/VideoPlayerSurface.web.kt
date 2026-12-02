package dev.nucleusframework.mediaplayer

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.webgl.WebGLRenderTarget
import androidx.compose.ui.platform.webgl.rememberWebGLRenderTarget
import androidx.compose.ui.unit.IntSize
import dev.nucleusframework.mediaplayer.util.FullScreenLayout
import dev.nucleusframework.mediaplayer.web.BrowserFullscreen
import dev.nucleusframework.mediaplayer.web.clearTexture
import dev.nucleusframework.mediaplayer.web.uploadVideoFrame
import dev.nucleusframework.mediaplayer.web.watchVideoEvents
import kotlinx.coroutines.channels.Channel
import org.w3c.dom.HTMLVideoElement

/**
 * Renders [playerState] in Compose's own canvas: each frame of the session's `<video>` element is
 * uploaded into a WebGL texture shared with Compose (`rememberWebGLRenderTarget`) and drawn like
 * any image, so [contentScale], clipping, the subtitles and [overlay] are plain Compose. The
 * element itself is never in the page. While [VideoPlayerState.isFullscreen] the page goes
 * fullscreen (the browser's Fullscreen API) with the video filling it; Esc leaves.
 */
@Composable
public actual fun VideoPlayerSurface(
    playerState: VideoPlayerState,
    modifier: Modifier,
    contentScale: ContentScale,
    overlay: @Composable () -> Unit,
) {
    BrowserFullscreen(playerState)
    if (playerState.isFullscreen) {
        FullScreenLayout(onDismissRequest = { playerState.isFullscreen = false }) {
            WebVideo(playerState, Modifier.fillMaxSize().background(Color.Black), contentScale, overlay)
        }
    } else {
        WebVideo(playerState, modifier, contentScale, overlay)
    }
}

@Composable
private fun WebVideo(
    playerState: VideoPlayerState,
    modifier: Modifier,
    contentScale: ContentScale,
    overlay: @Composable () -> Unit,
) {
    VideoSurfaceLayout(playerState, modifier, overlay) {
        val element = (playerState as? DefaultVideoPlayerState)?.playback?.videoOutput as? HTMLVideoElement
        if (element != null && playerState.hasMedia) {
            VideoTexture(element, contentScale)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun VideoTexture(
    video: HTMLVideoElement,
    contentScale: ContentScale,
) {
    // The texture has the video's own pixel size: a frame is copied into it as is.
    var frameSize by remember(video) { mutableStateOf(IntSize(video.videoWidth, video.videoHeight)) }
    val target = rememberWebGLRenderTarget(frameSize.coerceAtLeastOne()) ?: return
    val wake = remember(video) { Channel<Unit>(Channel.CONFLATED) }
    DisposableEffect(video) {
        // A new frame stands still while paused once it is decoded: after a seek, a load, a resize.
        val stop =
            watchVideoEvents(video) {
                val size = IntSize(video.videoWidth, video.videoHeight)
                if (size != frameSize && size.width > 0) frameSize = size
                wake.trySend(Unit)
            }
        onDispose { stop() }
    }
    LaunchedEffect(target, video) {
        while (true) {
            // Playing: a copy per Compose frame. Paused: a few frames after each event (the
            // decoder may hand the frame a moment after the event), then nothing until the next.
            if (video.paused) {
                repeat(SETTLE_FRAMES) { withFrameNanos { upload(target, video) } }
                wake.receive()
            } else {
                withFrameNanos { upload(target, video) }
            }
        }
    }
    Image(
        painter = target.painter,
        contentDescription = null,
        contentScale = contentScale,
        modifier = Modifier.fillMaxSize(),
    )
}

@OptIn(ExperimentalComposeUiApi::class)
private fun upload(
    target: WebGLRenderTarget,
    video: HTMLVideoElement,
) {
    // A texture of another size (the video changed size, the target not resized yet) is skipped.
    if (target.size.width != video.videoWidth || target.size.height != video.videoHeight) {
        // Applies the new size; transparent until a frame of that size arrives.
        target.render { clearTexture(target.webGLContext) }
        return
    }
    target.render { uploadVideoFrame(target.webGLContext, target.webGlTexture, video) }
}

private fun IntSize.coerceAtLeastOne(): IntSize = IntSize(width.coerceAtLeast(1), height.coerceAtLeast(1))

private const val SETTLE_FRAMES = 3
