package dev.nucleusframework.mediaplayer.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.application.Window
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.mediaplayer.SubtitleTrack
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerSurface
import dev.nucleusframework.mediaplayer.rememberVideoPlayerState

private const val TRACK_PREFIX = "track:"
private const val DEFAULT_URL = "https://media.w3.org/2010/05/sintel/trailer.mp4"

/**
 * Opens the first argument (a path or URL), or a public trailer, with the subtitle file of the
 * second if any, or its `track:N`: the media's own N-th subtitle track (from 0).
 */
fun main(args: Array<String>) {
    val initial = args.firstOrNull() ?: DEFAULT_URL
    val subtitles = args.getOrNull(1)
    nucleusApplication(args = args, enableSingleInstance = false) {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Nucleus Media Player",
            state = rememberWindowState(width = 960.dp, height = 640.dp),
        ) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PlayerScreen(initial, subtitles)
            }
        }
    }
}

@Composable
private fun PlayerScreen(
    initial: String,
    subtitles: String?,
) {
    val player = rememberVideoPlayerState()
    var source by remember { mutableStateOf(initial) }
    LaunchedEffect(Unit) {
        player.openUri(initial)
        subtitles?.takeUnless { it.startsWith(TRACK_PREFIX) }?.let {
            player.selectSubtitleTrack(SubtitleTrack(label = "Subtitles", language = "", src = it))
        }
    }
    val textTrack = subtitles?.takeIf { it.startsWith(TRACK_PREFIX) }?.removePrefix(TRACK_PREFIX)?.toIntOrNull()
    val textTracks = player.tracks.filter { it.type == TrackType.TEXT }
    LaunchedEffect(textTrack, textTracks.size) {
        textTracks.getOrNull(textTrack ?: return@LaunchedEffect)?.takeUnless { it.selected }?.let(player::selectTrack)
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = source,
                onValueChange = { source = it },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = { player.openUri(source) }) { Text("Open") }
        }
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 8.dp)
                .background(Color.Black),
        ) {
            VideoPlayerSurface(playerState = player, modifier = Modifier.fillMaxSize())
            if (player.isLoading) Text("Loading…", color = Color.White, modifier = Modifier.align(Alignment.Center))
            player.error?.let { Text("$it", color = Color.Red, modifier = Modifier.align(Alignment.TopStart)) }
        }
        Controls(player)
    }
}

@Composable
private fun Controls(player: VideoPlayerState) {
    Slider(
        value = player.sliderPos,
        onValueChange = { player.seekStart(it) },
        onValueChangeFinished = { player.seekFinished() },
        valueRange = 0f..1000f,
    )
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { if (player.isPlaying) player.pause() else player.play() }) {
            Text(if (player.isPlaying) "Pause" else "Play")
        }
        Button(onClick = { player.stop() }) { Text("Stop") }
        Button(onClick = { player.toggleFullscreen() }) { Text("Fullscreen") }
        Button(onClick = { player.loop = !player.loop }) { Text(if (player.loop) "Loop: on" else "Loop: off") }
        Text("${player.positionText} / ${player.durationText}", color = Color.White)
        Text("Volume", color = Color.White)
        Slider(value = player.volume, onValueChange = { player.volume = it }, modifier = Modifier.width(160.dp))
        val meta = player.metadata
        Text("${meta.width ?: "?"}×${meta.height ?: "?"} ${meta.mimeType ?: ""}", color = Color.White)
    }
}
