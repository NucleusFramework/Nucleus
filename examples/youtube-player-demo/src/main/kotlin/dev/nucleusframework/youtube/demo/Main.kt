package dev.nucleusframework.youtube.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.application.Window
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.youtube.YouTubePlaybackState
import dev.nucleusframework.youtube.YouTubePlayerState
import dev.nucleusframework.youtube.YouTubePlayerSurface
import dev.nucleusframework.youtube.rememberYouTubePlayerState
import dev.nucleusframework.youtube.youTubeVideoId

private const val DEFAULT_VIDEO = "https://www.youtube.com/watch?v=aqz-KE-bpKQ"

/** States in which the player shows the video's thumbnail. */
private val thumbnailStates = setOf(YouTubePlaybackState.UNSTARTED, YouTubePlaybackState.CUED)

/** Opens the first argument (a YouTube URL or id), or Big Buck Bunny. */
fun main(args: Array<String>) {
    val initial = args.firstOrNull() ?: DEFAULT_VIDEO
    nucleusApplication(args = args, enableSingleInstance = false) {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Nucleus YouTube Player",
            state = rememberWindowState(width = 960.dp, height = 720.dp),
        ) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PlayerScreen(initial)
            }
        }
    }
}

@Composable
private fun PlayerScreen(initial: String) {
    val player = rememberYouTubePlayerState(videoId = youTubeVideoId(initial))
    var source by remember { mutableStateOf(initial) }

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = source,
                onValueChange = { source = it },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = { youTubeVideoId(source)?.let { player.load(it) } }) { Text("Load") }
        }
        YouTubePlayerSurface(
            state = player,
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
        ) {
            // A Compose play button over the thumbnail, as YouTube's policies allow.
            if (player.isReady && player.playbackState in thumbnailStates) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    FilledIconButton(onClick = player::play, modifier = Modifier.size(72.dp)) {
                        Text("▶", style = MaterialTheme.typography.headlineMedium)
                    }
                }
            }
        }
        Controls(player)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = player.loop, onCheckedChange = { player.loop = it })
            Text("Loop")
        }
        Text(
            "${player.playbackState} · ${player.currentTime.format()} / ${player.duration.format()} · " +
                "buffered ${(player.bufferedFraction * 100).toInt()}% · speed ${player.playbackSpeed}" +
                (player.error?.let { " · error $it" } ?: ""),
        )
    }
}

@Composable
private fun Controls(player: YouTubePlayerState) {
    var scrub by remember { mutableStateOf<Float?>(null) }
    Slider(
        value = scrub ?: player.currentTime.toFloat(),
        onValueChange = { scrub = it },
        onValueChangeFinished = {
            scrub?.let { player.seekTo(it.toDouble()) }
            scrub = null
        },
        valueRange = 0f..player.duration.toFloat().coerceAtLeast(1f),
    )
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = player::togglePlayPause) { Text(if (player.isPlaying) "Pause" else "Play") }
        Button(onClick = player::stop) { Text("Stop") }
        Button(onClick = { player.seekTo(player.currentTime - 10) }) { Text("-10 s") }
        Button(onClick = { player.seekTo(player.currentTime + 10) }) { Text("+10 s") }
        Button(onClick = { player.isMuted = !player.isMuted }) { Text(if (player.isMuted) "Unmute" else "Mute") }
        Button(onClick = { player.playbackSpeed = if (player.playbackSpeed == 1f) 1.5f else 1f }) {
            Text("Speed")
        }
        Text("Volume")
        Slider(value = player.volume, onValueChange = { player.volume = it }, modifier = Modifier.width(160.dp))
    }
}

private fun Double.format(): String {
    val total = toInt()
    return "%d:%02d".format(total / 60, total % 60)
}
