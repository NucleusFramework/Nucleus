package dev.nucleusframework.player.tools

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.SubtitleTrack
import dev.nucleusframework.mediaplayer.TrackType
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
import dev.nucleusframework.player.designsystem.Choice
import dev.nucleusframework.player.designsystem.PlayerTheme
import dev.nucleusframework.player.designsystem.SecondaryButton
import dev.nucleusframework.player.designsystem.Section
import dev.nucleusframework.player.designsystem.Text
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import java.io.File

/** A choice of a track list: the engine's choice, or one of its tracks. */
@Immutable
sealed interface TrackChoice {
    val label: String

    data class Auto(
        override val label: String,
    ) : TrackChoice

    data class Track(
        val track: MediaTrack,
        override val label: String,
    ) : TrackChoice

    data class External(
        val subtitle: SubtitleTrack,
    ) : TrackChoice {
        override val label: String get() = "${subtitle.label} (file)"
    }
}

@Immutable
data class TracksState(
    val facts: MediaFacts = MediaFacts(),
)

sealed interface TracksIntent {
    data class Choose(
        val type: TrackType,
        val choice: TrackChoice,
    ) : TracksIntent

    data object LoadSubtitleFile : TracksIntent
}

sealed interface TracksEvent {
    data class Observed(
        val facts: MediaFacts,
    ) : TracksEvent
}

object TracksReducer : Reducer<TracksState, TracksEvent> {
    override fun reduce(
        state: TracksState,
        event: TracksEvent,
    ): TracksState =
        when (event) {
            is TracksEvent.Observed -> state.copy(facts = event.facts)
        }
}

@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@Inject
class TracksViewModel(
    private val gateway: ToolsGateway,
) : MviViewModel<TracksState, TracksIntent, TracksEvent, Nothing>(TracksState(), TracksReducer) {
    init {
        launch { gateway.facts().collect { dispatch(TracksEvent.Observed(it)) } }
    }

    override suspend fun handle(intent: TracksIntent) {
        when (intent) {
            is TracksIntent.Choose ->
                when (val choice = intent.choice) {
                    is TrackChoice.Auto -> {
                        gateway.clearTrack(intent.type)
                        if (intent.type == TrackType.TEXT) gateway.showSubtitles(null)
                    }
                    is TrackChoice.Track -> {
                        if (intent.type == TrackType.TEXT) gateway.showSubtitles(null)
                        gateway.selectTrack(choice.track)
                    }
                    is TrackChoice.External -> {
                        gateway.clearTrack(TrackType.TEXT)
                        gateway.showSubtitles(choice.subtitle)
                    }
                }
            TracksIntent.LoadSubtitleFile -> {
                val path = io { gateway.pickSubtitleFile() } ?: return
                val file = File(path)
                gateway.clearTrack(TrackType.TEXT)
                gateway.showSubtitles(SubtitleTrack(file.nameWithoutExtension, "", file.toURI().toString()))
            }
        }
    }
}

/** Audio languages, video variants and subtitles, the stream's or a file's. */
@ContributesIntoSet(AppScope::class)
@Inject
class TracksFeature(
    private val shell: ShellCommands,
) : Feature {
    override val descriptor = FeatureDescriptor(ID, "Tracks and subtitles", Slot.Tool, order = 1)

    @Composable
    override fun Content() {
        val vm = metroViewModel<TracksViewModel>()
        val state by vm.state.collectAsState()
        val facts = state.facts
        if (!facts.hasMedia) {
            Text("Open a media to choose its tracks.", color = PlayerTheme.colors.textMuted)
            return
        }
        TrackSection("Audio", TrackType.AUDIO, facts, "Default") { vm.onIntent(it) }
        TrackSection("Video", TrackType.VIDEO, facts, "Automatic (adaptive)") { vm.onIntent(it) }
        Section("Subtitles") {
            val embedded = facts.tracks.filter { it.type == TrackType.TEXT }.map { TrackChoice.Track(it, describe(it)) }
            val external = facts.externalSubtitles.map { TrackChoice.External(it) }
            val off = TrackChoice.Auto("Off")
            val options = listOf(off) + embedded + external
            val selected =
                facts.subtitle?.let { sub -> external.firstOrNull { it.subtitle == sub } }
                    ?: embedded.firstOrNull { it.track.selected }
                    ?: off
            Choice(options, selected, { it.label }, Modifier.fillMaxWidth()) {
                vm.onIntent(TracksIntent.Choose(TrackType.TEXT, it))
            }
            SecondaryButton("Load a subtitle file (SRT, WebVTT)…") { vm.onIntent(TracksIntent.LoadSubtitleFile) }
        }
    }

    @Composable
    override fun menus(): List<MenuContribution> {
        val open = MenuAction("${descriptor.title}…") { shell.send(ShellRequest.OpenTool(ID)) }
        return listOf(MenuContribution(Menu.Tools, listOf(open), order = descriptor.order)) +
            MenuContribution(Menu.Subtitle, listOf(open))
    }

    companion object {
        val ID = FeatureId("tools.tracks")
    }
}

@Composable
private fun TrackSection(
    title: String,
    type: TrackType,
    facts: MediaFacts,
    autoLabel: String,
    onIntent: (TracksIntent) -> Unit,
) {
    Section(title) {
        val tracks = facts.tracks.filter { it.type == type }
        if (tracks.size <= 1) {
            Text(
                tracks.firstOrNull()?.let(::describe) ?: "None",
                color = PlayerTheme.colors.textMuted,
            )
            return@Section
        }
        val auto = TrackChoice.Auto(autoLabel)
        val options = listOf(auto) + tracks.map { TrackChoice.Track(it, describe(it)) }
        val selected = options.filterIsInstance<TrackChoice.Track>().firstOrNull { it.track.selected } ?: auto
        Choice(options, selected, { it.label }, Modifier.fillMaxWidth()) { onIntent(TracksIntent.Choose(type, it)) }
    }
}

private fun describe(track: MediaTrack): String =
    buildList {
        track.label?.takeIf { it.isNotBlank() }?.let(::add)
        track.language
            ?.takeIf {
                it.isNotBlank()
            }?.let {
                add(
                    java.util.Locale
                        .forLanguageTag(it)
                        .displayLanguage
                        .ifEmpty { it },
                )
            }
        if (track.width > 0) add("${track.width}×${track.height}")
        if (track.bitrate > 0) add("${track.bitrate / 1000} kb/s")
    }.joinToString(" · ").ifEmpty { track.id }
