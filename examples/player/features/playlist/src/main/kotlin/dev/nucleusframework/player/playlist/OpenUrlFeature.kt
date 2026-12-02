package dev.nucleusframework.player.playlist

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import dev.nucleusframework.player.core.feature.Feature
import dev.nucleusframework.player.core.feature.FeatureDescriptor
import dev.nucleusframework.player.core.feature.FeatureId
import dev.nucleusframework.player.core.feature.Slot
import dev.nucleusframework.player.designsystem.PlayerDimens
import dev.nucleusframework.player.designsystem.PlayerTheme
import dev.nucleusframework.player.designsystem.PrimaryButton
import dev.nucleusframework.player.designsystem.SecondaryButton
import dev.nucleusframework.player.designsystem.Section
import dev.nucleusframework.player.designsystem.Text
import dev.nucleusframework.player.designsystem.TextField
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.metroViewModel

/** "Open network stream": a URL (file, HLS, DASH, Smooth Streaming) and the ones opened lately. */
@ContributesIntoSet(AppScope::class)
@Inject
class OpenUrlFeature : Feature {
    override val descriptor = FeatureDescriptor(ID, "Open network stream", Slot.Tool)

    @Composable
    override fun Content() {
        val vm = metroViewModel<PlaylistViewModel>()
        val state by vm.state.collectAsState()
        Section("Network URL") {
            TextField(
                state.urlInput,
                { vm.onIntent(PlaylistIntent.EditUrl(it)) },
                Modifier.fillMaxWidth(),
                placeholder = "https://example.com/stream.m3u8",
            )
            Text(
                "HTTP(S) files and HLS (.m3u8), DASH (.mpd) and Smooth Streaming (.ism/Manifest) streams.",
                color = PlayerTheme.colors.textMuted,
                style = PlayerTheme.typography.small,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(PlayerDimens.gap)) {
                PrimaryButton("Play", enabled = state.urlInput.isNotBlank()) { vm.onIntent(PlaylistIntent.OpenUrl()) }
                SecondaryButton("Enqueue", enabled = state.urlInput.isNotBlank()) {
                    vm.onIntent(PlaylistIntent.OpenUrl(append = true))
                }
                SecondaryButton("Cancel") { vm.onIntent(PlaylistIntent.CancelUrl) }
            }
        }
        if (state.recentUrls.isNotEmpty()) {
            Section("Recent") {
                state.recentUrls.forEach { url ->
                    Text(
                        url,
                        Modifier.fillMaxWidth().clickable { vm.onIntent(PlaylistIntent.EditUrl(url)) },
                        color = PlayerTheme.colors.accent,
                        maxLines = 1,
                    )
                }
            }
        }
    }

    companion object {
        val ID = FeatureId("playlist.open-url")
    }
}
