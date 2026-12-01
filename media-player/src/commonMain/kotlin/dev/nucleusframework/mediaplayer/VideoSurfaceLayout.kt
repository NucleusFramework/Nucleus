package dev.nucleusframework.mediaplayer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nucleusframework.mediaplayer.subtitle.ComposeSubtitleLayer
import androidx.compose.foundation.text.BasicText as Text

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
        // Subtitles carried by the media itself (a selected text track): the same style.
        val cues = playerState.cues
        if (playerState.hasMedia && cues.isNotEmpty()) {
            Box(
                Modifier.fillMaxSize().padding(bottom = CUE_BOTTOM_PADDING),
                contentAlignment = Alignment.BottomCenter,
            ) {
                Text(
                    text = cues.joinToString("\n"),
                    style = playerState.subtitleTextStyle.copy(textAlign = TextAlign.Center),
                    modifier = Modifier.background(playerState.subtitleBackgroundColor).padding(CUE_PADDING),
                )
            }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            overlay()
        }
    }
}

private const val MILLIS = 1000.0
private val CUE_BOTTOM_PADDING = 24.dp
private val CUE_PADDING = 6.dp
