package dev.nucleusframework.mediaplayer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.WebElementView
import dev.nucleusframework.mediaplayer.util.FullScreenLayout
import dev.nucleusframework.mediaplayer.web.applyContentScale
import dev.nucleusframework.mediaplayer.web.applyInteropBehindCanvas
import dev.nucleusframework.mediaplayer.web.videoRatioClip
import org.w3c.dom.HTMLVideoElement

/** Renders [playerState] in an HTML video element, with [overlay] drawn on top. */
@Composable
public actual fun VideoPlayerSurface(
    playerState: VideoPlayerState,
    modifier: Modifier,
    contentScale: ContentScale,
    overlay: @Composable () -> Unit,
) {
    if (playerState.isFullscreen) {
        FullScreenLayout(onDismissRequest = { playerState.isFullscreen = false }) {
            WebVideo(playerState, Modifier.fillMaxSize().background(Color.Black), contentScale, overlay)
        }
    } else {
        WebVideo(playerState, modifier, contentScale, overlay)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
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
            val ratio = playerState.aspectRatio
            Box(Modifier.fillMaxSize().videoRatioClip(ratio, contentScale))
            key(element) {
                @Suppress("DEPRECATION")
                WebElementView(
                    factory = { element },
                    modifier = Modifier.fillMaxSize(),
                    update = { video ->
                        video.applyInteropBehindCanvas()
                        video.applyContentScale(contentScale, ratio)
                    },
                )
            }
        }
    }
}
