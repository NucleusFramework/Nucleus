package dev.nucleusframework.mediaplayer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.application.Window
import dev.nucleusframework.mediaplayer.desktop.DesktopVideoOutput
import dev.nucleusframework.window.tao.TextureView

/**
 * Desktop surface: the session's GPU texture through window-runtime's `TextureView` (no CPU
 * copy), with the common subtitles and [overlay] on top. While [VideoPlayerState.isFullscreen]
 * the video moves to a fullscreen Tao window, which Esc or closing leaves.
 */
@Composable
public actual fun VideoPlayerSurface(
    playerState: VideoPlayerState,
    modifier: Modifier,
    contentScale: ContentScale,
    overlay: @Composable () -> Unit,
) {
    DesktopVideoSurface(playerState, modifier, contentScale, overlay, inFullscreenWindow = false)
    if (playerState.isFullscreen) {
        FullscreenVideoWindow(playerState) {
            DesktopVideoSurface(
                playerState,
                Modifier.fillMaxSize().background(Color.Black),
                contentScale,
                overlay,
                inFullscreenWindow = true,
            )
        }
    }
}

@Composable
private fun DesktopVideoSurface(
    playerState: VideoPlayerState,
    modifier: Modifier,
    contentScale: ContentScale,
    overlay: @Composable () -> Unit,
    inFullscreenWindow: Boolean,
) {
    VideoSurfaceLayout(playerState, modifier, overlay) {
        val output = (playerState as? DefaultVideoPlayerState)?.videoOutput as? DesktopVideoOutput
        if (output != null && playerState.hasMedia && (inFullscreenWindow || !playerState.isFullscreen)) {
            TextureView(
                source = output.source,
                modifier = Modifier.fillMaxSize(),
                controller = output.controller,
                filterQuality = FilterQuality.Low,
                contentScale = contentScale,
            )
        }
    }
}

@Composable
private fun FullscreenVideoWindow(
    playerState: VideoPlayerState,
    content: @Composable () -> Unit,
) {
    Window(
        onCloseRequest = { playerState.isFullscreen = false },
        undecorated = true,
        state = rememberWindowState(placement = WindowPlacement.Fullscreen),
        title = "Fullscreen Player",
        onKeyEvent = { event ->
            if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                playerState.isFullscreen = false
                true
            } else {
                false
            }
        },
    ) {
        content()
    }
}
