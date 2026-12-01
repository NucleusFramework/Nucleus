package dev.nucleusframework.mediaplayer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.nucleusframework.mediaplayer.subtitle.ComposeSubtitleLayer

/**
 * What every platform's [VideoPlayerSurface] draws around its video: the [video] itself, the
 * subtitles and the [overlay], stacked the same way everywhere. Only [video] is platform code.
 */
@Composable
internal fun VideoSurfaceLayout(
    playerState: VideoPlayerState,
    modifier: Modifier,
    overlay: @Composable () -> Unit,
    video: @Composable BoxScope.() -> Unit,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        video()
        if (playerState.hasMedia && playerState.subtitlesEnabled && playerState.currentSubtitleTrack != null) {
            ComposeSubtitleLayer(
                currentTimeMs = (playerState.currentTime * MILLIS).toLong(),
                durationMs = (playerState.duration * MILLIS).toLong(),
                isPlaying = playerState.isPlaying,
                subtitleTrack = playerState.currentSubtitleTrack,
                subtitlesEnabled = playerState.subtitlesEnabled,
                textStyle = playerState.subtitleTextStyle,
                backgroundColor = playerState.subtitleBackgroundColor,
            )
        }
        Box(modifier = Modifier.fillMaxSize()) {
            overlay()
        }
    }
}

private const val MILLIS = 1000.0
