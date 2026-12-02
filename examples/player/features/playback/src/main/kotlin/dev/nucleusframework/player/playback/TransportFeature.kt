package dev.nucleusframework.player.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import dev.nucleusframework.player.core.feature.Feature
import dev.nucleusframework.player.core.feature.FeatureDescriptor
import dev.nucleusframework.player.core.feature.FeatureId
import dev.nucleusframework.player.core.feature.Slot
import dev.nucleusframework.player.core.menu.Menu
import dev.nucleusframework.player.core.menu.MenuAction
import dev.nucleusframework.player.core.menu.MenuContribution
import dev.nucleusframework.player.designsystem.Choice
import dev.nucleusframework.player.designsystem.IconAction
import dev.nucleusframework.player.designsystem.PlayerIcons
import dev.nucleusframework.player.designsystem.PlayerSlider
import dev.nucleusframework.player.designsystem.PlayerTheme
import dev.nucleusframework.player.designsystem.Text
import dev.nucleusframework.player.designsystem.VerticalDivider
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.metroViewModel

private const val SKIP_MS = 10_000L
private const val VOLUME_STEP = 0.05f

/** The transport bar: seek slider with times, playback buttons, speed, volume. */
@ContributesIntoSet(AppScope::class)
@Inject
class TransportFeature : Feature {
    override val descriptor = FeatureDescriptor(ID, "Controls", Slot.Controls)

    @Composable
    override fun Content() {
        val vm = metroViewModel<PlaybackViewModel>()
        val state by vm.state.collectAsState()
        val s = state.snapshot
        Column(
            Modifier.fillMaxWidth().background(PlayerTheme.colors.panel).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val shownMs = state.dragging?.let { (it / 1000f * s.durationMs).toLong() } ?: s.positionMs
                Text(formatTime(shownMs), style = PlayerTheme.typography.mono)
                PlayerSlider(
                    value = state.slider,
                    onValueChange = { vm.onIntent(PlaybackIntent.SeekDrag(it)) },
                    onValueChangeFinished = { vm.onIntent(PlaybackIntent.SeekFinished) },
                    valueRange = 0f..1000f,
                    enabled = s.hasMedia && !s.isLive,
                    modifier = Modifier.weight(1f),
                )
                Text(if (s.isLive) "LIVE" else formatTime(s.durationMs), style = PlayerTheme.typography.mono)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                IconAction(
                    if (s.isPlaying) PlayerIcons.Pause else PlayerIcons.Play,
                    if (s.isPlaying) "Pause (Space)" else "Play (Space)",
                    enabled = s.hasMedia,
                ) { vm.onIntent(PlaybackIntent.TogglePlay) }
                IconAction(PlayerIcons.Stop, "Stop", enabled = s.hasMedia) { vm.onIntent(PlaybackIntent.Stop) }
                Spacer(Modifier.width(6.dp))
                IconAction(PlayerIcons.Previous, "Previous (P)", enabled = s.playlistSize > 0) {
                    vm.onIntent(PlaybackIntent.Previous)
                }
                IconAction(PlayerIcons.Back, "Back 10 s (←)", enabled = s.hasMedia) {
                    vm.onIntent(PlaybackIntent.SkipBy(-SKIP_MS))
                }
                IconAction(PlayerIcons.Forward, "Forward 10 s (→)", enabled = s.hasMedia) {
                    vm.onIntent(PlaybackIntent.SkipBy(SKIP_MS))
                }
                IconAction(
                    PlayerIcons.Next,
                    "Next (N)",
                    enabled = s.playlistSize > 1,
                ) { vm.onIntent(PlaybackIntent.Next) }
                Spacer(Modifier.width(6.dp))
                VerticalDivider(Modifier.padding(vertical = 4.dp))
                Spacer(Modifier.width(6.dp))
                IconAction(PlayerIcons.Fullscreen, "Fullscreen (F)", enabled = s.hasMedia) {
                    vm.onIntent(PlaybackIntent.ToggleFullscreen)
                }
                IconAction(PlayerIcons.Playlist, "Playlist (Ctrl+L)") { vm.onIntent(PlaybackIntent.ToggleSidebar) }
                Spacer(Modifier.weight(1f))
                Text(
                    s.title.orEmpty(),
                    color = PlayerTheme.colors.textMuted,
                    maxLines = 1,
                    modifier = Modifier.weight(2f),
                )
                Choice(
                    options = PLAYBACK_SPEEDS,
                    selected = PLAYBACK_SPEEDS.minByOrNull { kotlin.math.abs(it - s.speed) } ?: 1f,
                    name = { "$it×" },
                    modifier = Modifier.width(84.dp),
                ) { vm.onIntent(PlaybackIntent.SetSpeed(it)) }
                IconAction(PlayerIcons.Volume, if (state.muted) "Unmute (M)" else "Mute (M)", active = state.muted) {
                    vm.onIntent(PlaybackIntent.ToggleMute)
                }
                PlayerSlider(
                    value = if (state.muted) 0f else s.volume,
                    onValueChange = { vm.onIntent(PlaybackIntent.SetVolume(it)) },
                    modifier = Modifier.width(110.dp),
                )
                Text("${((if (state.muted) 0f else s.volume) * 100).toInt()} %", style = PlayerTheme.typography.mono)
            }
        }
    }

    @Composable
    override fun keyHandler(): ((KeyEvent) -> Boolean) {
        val vm = metroViewModel<PlaybackViewModel>()
        return handler@{ event ->
            if (event.type != KeyEventType.KeyDown || event.isCtrlPressed || event.isMetaPressed) return@handler false
            val intent =
                when (event.key) {
                    Key.Spacebar -> PlaybackIntent.TogglePlay
                    Key.DirectionLeft -> PlaybackIntent.SkipBy(-SKIP_MS)
                    Key.DirectionRight -> PlaybackIntent.SkipBy(SKIP_MS)
                    Key.DirectionUp -> PlaybackIntent.VolumeBy(VOLUME_STEP)
                    Key.DirectionDown -> PlaybackIntent.VolumeBy(-VOLUME_STEP)
                    Key.M -> PlaybackIntent.ToggleMute
                    Key.F -> PlaybackIntent.ToggleFullscreen
                    Key.N -> PlaybackIntent.Next
                    Key.P -> PlaybackIntent.Previous
                    Key.S -> PlaybackIntent.Stop
                    else -> return@handler false
                }
            vm.onIntent(intent)
            true
        }
    }

    @Composable
    override fun menus(): List<MenuContribution> {
        val vm = metroViewModel<PlaybackViewModel>()
        val state by vm.state.collectAsState()
        val s = state.snapshot
        val go = vm::onIntent
        return listOf(
            MenuContribution(
                Menu.Playback,
                listOf(
                    MenuAction(
                        if (s.isPlaying) "Pause" else "Play",
                        "Space",
                        enabled = s.hasMedia,
                    ) { go(PlaybackIntent.TogglePlay) },
                    MenuAction("Stop", "S", enabled = s.hasMedia) { go(PlaybackIntent.Stop) },
                    MenuAction("Previous", "P", enabled = s.playlistSize > 0) { go(PlaybackIntent.Previous) },
                    MenuAction("Next", "N", enabled = s.playlistSize > 1) { go(PlaybackIntent.Next) },
                    null,
                    MenuAction("Jump back 10 s", "←", enabled = s.hasMedia) { go(PlaybackIntent.SkipBy(-SKIP_MS)) },
                    MenuAction("Jump forward 10 s", "→", enabled = s.hasMedia) { go(PlaybackIntent.SkipBy(SKIP_MS)) },
                    null,
                ) +
                    PLAYBACK_SPEEDS.map { speed ->
                        MenuAction("Speed $speed×", selected = speed == s.speed) { go(PlaybackIntent.SetSpeed(speed)) }
                    },
            ),
            MenuContribution(
                Menu.Audio,
                listOf(
                    MenuAction(
                        if (state.muted) "Unmute" else "Mute",
                        "M",
                        selected = state.muted,
                    ) { go(PlaybackIntent.ToggleMute) },
                    MenuAction("Volume up", "↑") { go(PlaybackIntent.VolumeBy(VOLUME_STEP)) },
                    MenuAction("Volume down", "↓") { go(PlaybackIntent.VolumeBy(-VOLUME_STEP)) },
                ),
            ),
            MenuContribution(
                Menu.Video,
                listOf(
                    MenuAction("Fullscreen", "F", selected = s.isFullscreen, enabled = s.hasMedia) {
                        go(PlaybackIntent.ToggleFullscreen)
                    },
                ),
            ),
        )
    }

    companion object {
        val ID = FeatureId("playback.transport")
    }
}
