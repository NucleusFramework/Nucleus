package dev.nucleusframework.mediaplayer.subtitle

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import dev.nucleusframework.mediaplayer.SubtitleTrack
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A composable function that displays subtitles over a video player.
 * This component handles loading and parsing subtitle files, and displaying
 * the active subtitles at the current playback time.
 *
 * The format is read from the file: SRT, WebVTT, ASS / SSA, TTML, PGS (`.sup`) or CEA-608
 * captions in Scenarist SCC. Styles, positions and image cues are drawn as the file sets them.
 *
 * @param currentTimeMs The current playback time in milliseconds
 * @param durationMs The total duration of the media in milliseconds
 * @param isPlaying Whether the video is currently playing
 * @param subtitleTrack The current subtitle track, or null if no subtitle is selected
 * @param subtitlesEnabled Whether subtitles are enabled
 * @param modifier The modifier to be applied to the layout
 * @param textStyle The text style to be applied to the subtitle text
 * @param backgroundColor The background color of the subtitle box
 */
@Composable
public fun ComposeSubtitleLayer(
    currentTimeMs: Long,
    durationMs: Long,
    isPlaying: Boolean,
    subtitleTrack: SubtitleTrack?,
    subtitlesEnabled: Boolean,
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
    SubtitleFileLayer(
        currentTimeMs = currentTimeMs,
        isPlaying = isPlaying,
        subtitleTrack = subtitleTrack.takeIf { subtitlesEnabled },
        videoAspectRatio = 0f,
        textStyle = textStyle,
        backgroundColor = backgroundColor,
        modifier = modifier,
    )
}

/**
 * Loads [subtitleTrack], then draws its cues active at the playback time in the frame of a
 * video of [videoAspectRatio] (0 = the whole box).
 */
@Composable
internal fun SubtitleFileLayer(
    currentTimeMs: Long,
    isPlaying: Boolean,
    subtitleTrack: SubtitleTrack?,
    videoAspectRatio: Float,
    textStyle: TextStyle,
    backgroundColor: Color,
    modifier: Modifier = Modifier,
) {
    var subtitles by remember { mutableStateOf<SubtitleCueList?>(null) }
    LaunchedEffect(subtitleTrack) {
        subtitles = subtitleTrack?.let { loadSubtitles(it.src) }
    }
    val cueList = subtitles ?: return
    val timeMs = rememberSubtitleClock(currentTimeMs, isPlaying)
    SubtitleCueLayer(
        cues = cueList.getActiveCues(timeMs),
        videoAspectRatio = videoAspectRatio,
        textStyle = textStyle,
        backgroundColor = backgroundColor,
        modifier = modifier,
    )
}

/** Reads and parses a subtitle file; an unreadable or malformed file gives no cue. */
internal suspend fun loadSubtitles(src: String): SubtitleCueList =
    withContext(Dispatchers.Default) {
        try {
            parseSubtitles(src, loadSubtitleBytes(src))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            subtitleLogger.e { "Failed to parse subtitle file $src: ${e.message}" }
            SubtitleCueList()
        }
    }

/**
 * Loads the bytes of a subtitle file from the given source, empty when it cannot be read.
 * This is implemented in a platform-specific way.
 */
internal expect suspend fun loadSubtitleBytes(src: String): ByteArray

private val subtitleLogger = TaggedLogger("SubtitleLayer")
