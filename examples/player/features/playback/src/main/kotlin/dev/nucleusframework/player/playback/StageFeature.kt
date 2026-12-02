package dev.nucleusframework.player.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import dev.nucleusframework.mediaplayer.VideoPlayerSurface
import dev.nucleusframework.player.core.feature.Feature
import dev.nucleusframework.player.core.feature.FeatureDescriptor
import dev.nucleusframework.player.core.feature.FeatureId
import dev.nucleusframework.player.core.feature.Slot
import dev.nucleusframework.player.designsystem.Icon
import dev.nucleusframework.player.designsystem.PlayerIcons
import dev.nucleusframework.player.designsystem.PlayerShape
import dev.nucleusframework.player.designsystem.PlayerTheme
import dev.nucleusframework.player.designsystem.SecondaryButton
import dev.nucleusframework.player.designsystem.Text
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.metroViewModel

/** The picture: the video (a TextureView in the scene), its subtitles, an idle or error card. */
@ContributesIntoSet(AppScope::class)
@Inject
class StageFeature : Feature {
    override val descriptor = FeatureDescriptor(ID, "Video", Slot.Stage)

    @Composable
    override fun Content() {
        val vm = metroViewModel<PlaybackViewModel>()
        val state by vm.state.collectAsState()
        val snapshot = state.snapshot
        Box(
            Modifier
                .fillMaxSize()
                .background(PlayerTheme.colors.stage)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { vm.onIntent(PlaybackIntent.TogglePlay) },
                        onDoubleTap = { vm.onIntent(PlaybackIntent.ToggleFullscreen) },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            if (snapshot.hasMedia || snapshot.isLoading) {
                VideoPlayerSurface(vm.player, Modifier.fillMaxSize())
            }
            when {
                snapshot.error != null -> ErrorCard(snapshot.error) { vm.onIntent(PlaybackIntent.DismissError) }
                !snapshot.hasMedia && !snapshot.isLoading -> IdleCard()
                snapshot.isLoading -> Badge("Loading…")
            }
        }
    }

    companion object {
        val ID = FeatureId("playback.stage")
    }
}

@Composable
private fun IdleCard() {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Nucleus Player", color = Color.White, style = PlayerTheme.typography.title)
        Text(
            "Media › Open file (Ctrl+O) or Open network stream (Ctrl+N)",
            color = Color.White.copy(alpha = 0.7f),
        )
        Text(
            "Files, HLS, DASH and Smooth Streaming — decoded by the platform, drawn on the GPU",
            color = Color.White.copy(alpha = 0.5f),
            style = PlayerTheme.typography.small,
        )
    }
}

@Composable
private fun Badge(text: String) {
    Box(
        Modifier.background(Color.Black.copy(alpha = 0.6f), PlayerShape).padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(text, color = Color.White)
    }
}

@Composable
private fun ErrorCard(
    message: String,
    onDismiss: () -> Unit,
) {
    Column(
        Modifier
            .widthIn(max = 480.dp)
            .background(PlayerTheme.colors.panel, PlayerShape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(PlayerIcons.Error, null)
            Text("This media cannot be played", style = PlayerTheme.typography.heading)
        }
        Text(message, color = PlayerTheme.colors.textMuted)
        SecondaryButton("Dismiss", onClick = onDismiss)
    }
}
