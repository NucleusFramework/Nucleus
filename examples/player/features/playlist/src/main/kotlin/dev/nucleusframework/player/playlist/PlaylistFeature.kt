package dev.nucleusframework.player.playlist

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.mediaplayer.RepeatMode
import dev.nucleusframework.player.core.feature.Feature
import dev.nucleusframework.player.core.feature.FeatureDescriptor
import dev.nucleusframework.player.core.feature.FeatureId
import dev.nucleusframework.player.core.feature.Slot
import dev.nucleusframework.player.core.menu.Menu
import dev.nucleusframework.player.core.menu.MenuAction
import dev.nucleusframework.player.core.menu.MenuContribution
import dev.nucleusframework.player.designsystem.HorizontalDivider
import dev.nucleusframework.player.designsystem.IconAction
import dev.nucleusframework.player.designsystem.PlayerIcons
import dev.nucleusframework.player.designsystem.PlayerTheme
import dev.nucleusframework.player.designsystem.SecondaryButton
import dev.nucleusframework.player.designsystem.Text
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.metroViewModel

/** The side pane: the queue, which item plays, repeat and shuffle. */
@ContributesIntoSet(AppScope::class)
@Inject
class PlaylistFeature : Feature {
    override val descriptor = FeatureDescriptor(ID, "Playlist", Slot.Sidebar)

    @Composable
    override fun Content() {
        val vm = metroViewModel<PlaylistViewModel>()
        val state by vm.state.collectAsState()
        Column(Modifier.fillMaxSize().background(PlayerTheme.colors.panel)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text("Playlist", style = PlayerTheme.typography.heading)
                Text("  ${state.items.size}", color = PlayerTheme.colors.textMuted)
                Spacer(Modifier.weight(1f))
                IconAction(PlayerIcons.Add, "Add files…") { vm.onIntent(PlaylistIntent.AddFiles) }
                IconAction(
                    PlayerIcons.Open,
                    "Open network stream… (Ctrl+N)",
                ) { vm.onIntent(PlaylistIntent.ShowOpenUrl) }
                IconAction(PlayerIcons.Remove, "Remove (Delete)", enabled = state.selected in state.items.indices) {
                    vm.onIntent(PlaylistIntent.Remove(state.selected))
                }
                IconAction(PlayerIcons.MoveUp, "Move up", enabled = state.selected > 0) {
                    vm.onIntent(PlaylistIntent.Move(state.selected, -1))
                }
                IconAction(
                    PlayerIcons.MoveDown,
                    "Move down",
                    enabled = state.selected in 0 until state.items.lastIndex,
                ) {
                    vm.onIntent(PlaylistIntent.Move(state.selected, 1))
                }
                IconAction(PlayerIcons.Clear, "Clear the playlist", enabled = state.items.isNotEmpty()) {
                    vm.onIntent(PlaylistIntent.Clear)
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                IconAction(
                    PlayerIcons.Repeat,
                    "Repeat: ${repeatLabel(state.repeat)}",
                    active =
                        state.repeat != RepeatMode.OFF,
                ) {
                    vm.onIntent(PlaylistIntent.CycleRepeat)
                }
                Text(
                    repeatLabel(state.repeat),
                    color = PlayerTheme.colors.textMuted,
                    style = PlayerTheme.typography.small,
                )
                Spacer(Modifier.width(8.dp))
                IconAction(
                    PlayerIcons.Shuffle,
                    "Shuffle",
                    active = state.shuffle,
                ) { vm.onIntent(PlaylistIntent.ToggleShuffle) }
                Text(
                    if (state.shuffle) "Shuffle on" else "In order",
                    color = PlayerTheme.colors.textMuted,
                    style = PlayerTheme.typography.small,
                )
            }
            HorizontalDivider(Modifier.padding(top = 4.dp))
            if (state.items.isEmpty()) {
                Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Nothing queued yet.", color = PlayerTheme.colors.textMuted)
                    SecondaryButton("Open files…") { vm.onIntent(PlaylistIntent.OpenFiles) }
                    SecondaryButton("Open network stream…") { vm.onIntent(PlaylistIntent.ShowOpenUrl) }
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    itemsIndexed(state.items, key = { index, entry -> "$index:${entry.uri}" }) { index, entry ->
                        PlaylistRow(
                            index = index,
                            entry = entry,
                            playing = index == state.current,
                            selected = index == state.selected,
                            onSelect = { vm.onIntent(PlaylistIntent.Select(index)) },
                            onPlay = { vm.onIntent(PlaylistIntent.PlayAt(index)) },
                        )
                    }
                }
            }
        }
    }

    @Composable
    override fun keyHandler(): ((KeyEvent) -> Boolean) {
        val vm = metroViewModel<PlaylistViewModel>()
        return handler@{ event ->
            if (event.type != KeyEventType.KeyDown) return@handler false
            val command = if (Platform.Current == Platform.MacOS) event.isMetaPressed else event.isCtrlPressed
            val intent =
                when {
                    command && event.key == Key.O -> PlaylistIntent.OpenFiles
                    command && event.key == Key.N -> PlaylistIntent.ShowOpenUrl
                    !command && event.key == Key.Delete && vm.state.value.selected >= 0 ->
                        PlaylistIntent.Remove(vm.state.value.selected)
                    !command && event.key == Key.Enter && vm.state.value.selected >= 0 ->
                        PlaylistIntent.PlayAt(vm.state.value.selected)
                    else -> return@handler false
                }
            vm.onIntent(intent)
            true
        }
    }

    @Composable
    override fun menus(): List<MenuContribution> {
        val vm = metroViewModel<PlaylistViewModel>()
        val state by vm.state.collectAsState()
        val command = if (Platform.Current == Platform.MacOS) "⌘" else "Ctrl+"
        return listOf(
            MenuContribution(
                Menu.Media,
                listOf(
                    MenuAction("Open file…", "${command}O") { vm.onIntent(PlaylistIntent.OpenFiles) },
                    MenuAction("Open network stream…", "${command}N") { vm.onIntent(PlaylistIntent.ShowOpenUrl) },
                    MenuAction("Add files to the playlist…") { vm.onIntent(PlaylistIntent.AddFiles) },
                    null,
                    MenuAction(
                        "Clear the playlist",
                        enabled = state.items.isNotEmpty(),
                    ) { vm.onIntent(PlaylistIntent.Clear) },
                ),
            ),
            MenuContribution(
                Menu.Playback,
                order = 1,
                actions =
                    listOf(null) +
                        RepeatMode.entries.map { mode ->
                            MenuAction(repeatLabel(mode), selected = state.repeat == mode) {
                                if (state.repeat != mode) {
                                    repeat(
                                        (mode.ordinal - state.repeat.ordinal + RepeatMode.entries.size) %
                                            RepeatMode.entries.size,
                                    ) {
                                        vm.onIntent(PlaylistIntent.CycleRepeat)
                                    }
                                }
                            }
                        } +
                        MenuAction("Shuffle", selected = state.shuffle) { vm.onIntent(PlaylistIntent.ToggleShuffle) },
            ),
        )
    }

    companion object {
        val ID = FeatureId("playlist")
    }
}

private fun repeatLabel(mode: RepeatMode): String =
    when (mode) {
        RepeatMode.OFF -> "No repeat"
        RepeatMode.ONE -> "Repeat one"
        RepeatMode.ALL -> "Repeat all"
    }

@Composable
private fun PlaylistRow(
    index: Int,
    entry: PlaylistEntry,
    playing: Boolean,
    selected: Boolean,
    onSelect: () -> Unit,
    onPlay: () -> Unit,
) {
    val colors = PlayerTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) colors.selection else Color.Transparent)
            .pointerInput(entry) { detectTapGestures(onTap = { onSelect() }, onDoubleTap = { onPlay() }) }
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.width(22.dp), contentAlignment = Alignment.CenterEnd) {
            Text(
                if (playing) "▶" else "${index + 1}",
                color = if (playing) colors.accent else colors.textMuted,
                style = PlayerTheme.typography.small,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(entry.title, color = if (playing) colors.accent else colors.text, maxLines = 1)
            if (entry.uri.contains("://")) {
                Text(entry.uri, color = colors.textMuted, style = PlayerTheme.typography.small, maxLines = 1)
            }
        }
    }
}
