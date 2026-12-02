package dev.nucleusframework.player.tools

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.lifecycle.ViewModel
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.mediaplayer.PlaybackStats
import dev.nucleusframework.player.core.feature.Feature
import dev.nucleusframework.player.core.feature.FeatureDescriptor
import dev.nucleusframework.player.core.feature.FeatureId
import dev.nucleusframework.player.core.feature.Slot
import dev.nucleusframework.player.core.menu.Menu
import dev.nucleusframework.player.core.menu.MenuAction
import dev.nucleusframework.player.core.menu.MenuContribution
import dev.nucleusframework.player.core.mvi.MviViewModel
import dev.nucleusframework.player.core.mvi.Reducer
import dev.nucleusframework.player.core.shell.ShellCommands
import dev.nucleusframework.player.core.shell.ShellRequest
import dev.nucleusframework.player.designsystem.LabeledRow
import dev.nucleusframework.player.designsystem.PlayerTheme
import dev.nucleusframework.player.designsystem.Section
import dev.nucleusframework.player.designsystem.Text
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.delay

private const val STATS_PERIOD_MS = 500L

@Immutable
data class InfoState(
    val facts: MediaFacts = MediaFacts(),
    val stats: PlaybackStats = PlaybackStats(),
)

sealed interface InfoEvent {
    data class Facts(
        val facts: MediaFacts,
    ) : InfoEvent

    data class Stats(
        val stats: PlaybackStats,
    ) : InfoEvent
}

object InfoReducer : Reducer<InfoState, InfoEvent> {
    override fun reduce(
        state: InfoState,
        event: InfoEvent,
    ): InfoState =
        when (event) {
            is InfoEvent.Facts -> state.copy(facts = event.facts)
            is InfoEvent.Stats -> state.copy(stats = event.stats)
        }
}

@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@Inject
class MediaInfoViewModel(
    private val gateway: ToolsGateway,
) : MviViewModel<InfoState, Unit, InfoEvent, Nothing>(InfoState(), InfoReducer) {
    init {
        launch { gateway.facts().collect { dispatch(InfoEvent.Facts(it)) } }
        launch {
            while (true) {
                dispatch(InfoEvent.Stats(gateway.stats()))
                delay(STATS_PERIOD_MS)
            }
        }
    }

    override suspend fun handle(intent: Unit) = Unit
}

/** "Media information": what the media is, and how playback goes (frames shown and dropped, buffer). */
@ContributesIntoSet(AppScope::class)
@Inject
class MediaInfoFeature(
    private val shell: ShellCommands,
) : Feature {
    override val descriptor = FeatureDescriptor(ID, "Media information", Slot.Tool, order = 2)

    @Composable
    override fun Content() {
        val vm = metroViewModel<MediaInfoViewModel>()
        val state by vm.state.collectAsState()
        val f = state.facts
        if (!f.hasMedia) {
            Text("No media open.", color = PlayerTheme.colors.textMuted)
            return
        }
        Section("General") {
            Fact("Title", f.title)
            Fact("Location", f.uri)
            Fact("Type", f.mimeType)
            Fact("Duration", f.durationMs?.let { "%.3f s".format(it / 1000.0) })
            Fact("Bitrate", f.bitrate?.let { "${it / 1000} kb/s" })
        }
        Section("Video") {
            Fact("Size", f.width?.let { "$it × ${f.height} px" })
            Fact("Frame rate", f.frameRate?.let { "%.3f fps".format(it) })
        }
        Section("Audio") {
            Fact("Channels", f.audioChannels?.toString())
            Fact("Sample rate", f.audioSampleRate?.let { "$it Hz" })
        }
        Section("Statistics") {
            Fact("Frames shown", state.stats.renderedFrames.toString())
            Fact("Frames dropped", state.stats.droppedFrames.toString())
            Fact("Buffered ahead", "%.1f s".format(state.stats.bufferedAheadMs / 1000.0))
        }
    }

    @Composable
    override fun menus(): List<MenuContribution> {
        val open = MenuAction("${descriptor.title}…", "Ctrl+I") { shell.send(ShellRequest.OpenTool(ID)) }
        return listOf(MenuContribution(Menu.Tools, listOf(open), order = descriptor.order))
    }

    @Composable
    override fun keyHandler(): ((KeyEvent) -> Boolean) =
        handler@{ event ->
            val command = if (Platform.Current == Platform.MacOS) event.isMetaPressed else event.isCtrlPressed
            if (event.type != KeyEventType.KeyDown || !command || event.key != Key.I) return@handler false
            shell.send(ShellRequest.OpenTool(ID))
            true
        }

    companion object {
        val ID = FeatureId("tools.info")
    }
}

@Composable
private fun Fact(
    label: String,
    value: String?,
) {
    LabeledRow(label) {
        Text(
            value ?: "—",
            Modifier.weight(1f),
            color =
                if (value ==
                    null
                ) {
                    PlayerTheme.colors.textMuted
                } else {
                    PlayerTheme.colors.text
                },
        )
    }
}
