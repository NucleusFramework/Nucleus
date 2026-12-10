package dev.nucleusframework.mediaplayer.subtitle

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

/**
 * A composable function that displays subtitles.
 *
 * @param subtitles The subtitle cue list to display
 * @param currentTimeMs The current playback time in milliseconds
 * @param modifier The modifier to be applied to the layout
 * @param textStyle The text style to be applied to the subtitle text
 * @param backgroundColor The background color of the subtitle box
 */
@Composable
public fun SubtitleDisplay(
    subtitles: SubtitleCueList,
    currentTimeMs: Long,
    modifier: Modifier = Modifier,
    textStyle: TextStyle =
        TextStyle(
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Normal,
            textAlign = TextAlign.Center,
        ),
    backgroundColor: Color = Color.Black.copy(alpha = 0.5f),
) {
    // Get active cues at the current time
    val activeCues = subtitles.getActiveCues(currentTimeMs)

    if (activeCues.isNotEmpty()) {
        Box(
            modifier =
                modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            // Join all active cue texts with line breaks, keeping their styles
            val subtitleText =
                buildAnnotatedString {
                    activeCues.forEachIndexed { index, cue ->
                        if (index > 0) append('\n')
                        append(cue.toAnnotatedString())
                    }
                }

            BasicText(
                text = subtitleText,
                style = textStyle,
                modifier =
                    Modifier
                        .background(backgroundColor, shape = RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

/**
 * A composable function that displays subtitles with automatic time tracking.
 * This version automatically updates the display based on the current playback time.
 *
 * @param subtitles The subtitle cue list to display
 * @param currentTimeMs The current playback time in milliseconds
 * @param isPlaying Whether the video is currently playing
 * @param modifier The modifier to be applied to the layout
 * @param textStyle The text style to be applied to the subtitle text
 * @param backgroundColor The background color of the subtitle box
 */
@Composable
public fun AutoUpdatingSubtitleDisplay(
    subtitles: SubtitleCueList,
    currentTimeMs: Long,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    textStyle: TextStyle =
        TextStyle(
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Normal,
            textAlign = TextAlign.Center,
        ),
    backgroundColor: Color = Color.Black.copy(alpha = 0.5f),
) {
    val displayTimeMs = rememberSubtitleClock(currentTimeMs, isPlaying)

    SubtitleDisplay(
        subtitles = subtitles,
        currentTimeMs = displayTimeMs,
        modifier = modifier,
        textStyle = textStyle,
        backgroundColor = backgroundColor,
    )
}

/**
 * The playback time to show subtitles at: [currentTimeMs], advanced every frame while playing
 * so cues change on time between two position updates of the player.
 */
@Composable
internal fun rememberSubtitleClock(
    currentTimeMs: Long,
    isPlaying: Boolean,
): Long {
    var displayTimeMs by remember { mutableStateOf(currentTimeMs) }
    LaunchedEffect(currentTimeMs) {
        displayTimeMs = currentTimeMs
    }
    LaunchedEffect(isPlaying, currentTimeMs) {
        if (isPlaying) {
            var mark = TimeSource.Monotonic.markNow()
            while (true) {
                delay(FRAME_MS)
                val elapsed = mark.elapsedNow().inWholeMilliseconds
                mark = TimeSource.Monotonic.markNow()
                displayTimeMs += elapsed
            }
        }
    }
    return displayTimeMs
}

private const val FRAME_MS = 16L
