package dev.nucleusframework.mediaplayer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCueLayer
import dev.nucleusframework.mediaplayer.subtitle.SubtitleFileLayer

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
            SubtitleFileLayer(
                currentTimeMs = (playerState.currentTime * MILLIS).toLong(),
                isPlaying = playerState.isPlaying,
                subtitleTrack = playerState.currentSubtitleTrack,
                videoAspectRatio = playerState.aspectRatio,
                textStyle = playerState.subtitleTextStyle,
                backgroundColor = playerState.subtitleBackgroundColor,
            )
        }
        // Subtitles carried by the media itself (a selected text track): the same style.
        if (playerState.hasMedia) {
            SubtitleCueLayer(
                cues = playerState.subtitleCues,
                videoAspectRatio = playerState.aspectRatio,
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
