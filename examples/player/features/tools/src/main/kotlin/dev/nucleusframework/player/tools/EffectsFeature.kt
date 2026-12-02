package dev.nucleusframework.player.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.MAX_EQUALIZER_GAIN_DB
import dev.nucleusframework.mediaplayer.MAX_LOUDNESS_GAIN_DB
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
import dev.nucleusframework.player.designsystem.CheckboxRow
import dev.nucleusframework.player.designsystem.Choice
import dev.nucleusframework.player.designsystem.LabeledRow
import dev.nucleusframework.player.designsystem.PlayerSlider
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

/** The ten bands of a graphic equalizer, as VLC's. */
val EQUALIZER_FREQUENCIES: List<Float> = listOf(31f, 62f, 125f, 250f, 500f, 1_000f, 2_000f, 4_000f, 8_000f, 16_000f)

/** Ready-made curves, gains in dB per band of [EQUALIZER_FREQUENCIES]. */
enum class EqualizerPreset(
    val label: String,
    val gains: List<Float>,
) {
    Flat("Flat", List(10) { 0f }),
    Bass("Bass boost", listOf(7f, 6f, 5f, 3f, 1f, 0f, 0f, 0f, 0f, 0f)),
    Treble("Treble boost", listOf(0f, 0f, 0f, 0f, 0f, 1f, 3f, 5f, 6f, 7f)),
    Voice("Voice", listOf(-4f, -3f, -1f, 1f, 3f, 4f, 4f, 2f, 0f, -2f)),
    Rock("Rock", listOf(5f, 4f, 2f, -1f, -2f, -1f, 2f, 4f, 5f, 5f)),
    Classical("Classical", listOf(4f, 3f, 2f, 1f, 0f, 0f, 0f, 2f, 3f, 4f)),
    Custom("Custom", List(10) { 0f }),
}

@Immutable
data class EffectsState(
    val gains: List<Float> = List(EQUALIZER_FREQUENCIES.size) { 0f },
    val loudnessDb: Float = 0f,
    val preservesPitch: Boolean = true,
) {
    val preset: EqualizerPreset
        get() =
            EqualizerPreset.entries.firstOrNull { it != EqualizerPreset.Custom && it.gains == gains }
                ?: EqualizerPreset.Custom
}

sealed interface EffectsIntent {
    data class SetGain(
        val band: Int,
        val db: Float,
    ) : EffectsIntent

    data class ApplyPreset(
        val preset: EqualizerPreset,
    ) : EffectsIntent

    data class SetLoudness(
        val db: Float,
    ) : EffectsIntent

    data class SetPreservesPitch(
        val preserves: Boolean,
    ) : EffectsIntent

    data object Reset : EffectsIntent
}

sealed interface EffectsEvent {
    data class Changed(
        val state: EffectsState,
    ) : EffectsEvent
}

object EffectsReducer : Reducer<EffectsState, EffectsEvent> {
    override fun reduce(
        state: EffectsState,
        event: EffectsEvent,
    ): EffectsState =
        when (event) {
            is EffectsEvent.Changed -> event.state
        }
}

/** Equalizer, loudness gain and pitch: the same processing on every platform, measured on the output. */
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@Inject
class EffectsViewModel(
    private val gateway: ToolsGateway,
) : MviViewModel<EffectsState, EffectsIntent, EffectsEvent, Nothing>(EffectsState(), EffectsReducer) {
    init {
        val saved = gateway.saved
        val gains =
            saved.equalizerDb.takeIf { it.size == EQUALIZER_FREQUENCIES.size }
                ?: List(EQUALIZER_FREQUENCIES.size) { 0f }
        apply(EffectsState(gains, saved.loudnessDb, gateway.preservesPitch))
    }

    override suspend fun handle(intent: EffectsIntent) {
        val s = state.value
        when (intent) {
            is EffectsIntent.SetGain ->
                apply(s.copy(gains = s.gains.toMutableList().also { it[intent.band] = intent.db.roundToHalf() }))
            is EffectsIntent.ApplyPreset ->
                if (intent.preset !=
                    EqualizerPreset.Custom
                ) {
                    apply(s.copy(gains = intent.preset.gains))
                }
            is EffectsIntent.SetLoudness -> apply(s.copy(loudnessDb = intent.db.roundToHalf()))
            is EffectsIntent.SetPreservesPitch -> apply(s.copy(preservesPitch = intent.preserves))
            EffectsIntent.Reset -> apply(EffectsState(preservesPitch = s.preservesPitch))
        }
    }

    private fun apply(next: EffectsState) {
        dispatch(EffectsEvent.Changed(next))
        // A flat curve is no filter at all: nothing to process.
        val bands =
            EQUALIZER_FREQUENCIES
                .zip(
                    next.gains,
                ).filter { it.second != 0f }
                .map { EqualizerBand(it.first, it.second) }
        gateway.setEffects(next.loudnessDb, bands)
        gateway.setPreservesPitch(next.preservesPitch)
        gateway.save { it.copy(equalizerDb = next.gains, loudnessDb = next.loudnessDb) }
    }

    private fun Float.roundToHalf(): Float = kotlin.math.round(this * 2f) / 2f
}

/** "Adjustments and effects": equalizer, loudness, pitch. */
@ContributesIntoSet(AppScope::class)
@Inject
class EffectsFeature(
    private val shell: ShellCommands,
) : Feature {
    override val descriptor = FeatureDescriptor(ID, "Audio effects", Slot.Tool, order = 0)

    @Composable
    override fun Content() {
        val vm = metroViewModel<EffectsViewModel>()
        val state by vm.state.collectAsState()
        Section("Equalizer") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice(EqualizerPreset.entries, state.preset, { it.label }, Modifier.width(160.dp)) {
                    vm.onIntent(EffectsIntent.ApplyPreset(it))
                }
                SecondaryButton("Reset") { vm.onIntent(EffectsIntent.Reset) }
            }
            EQUALIZER_FREQUENCIES.forEachIndexed { band, hz ->
                LabeledRow(frequencyLabel(hz), labelWidth = 64.dp) {
                    PlayerSlider(
                        value = state.gains[band],
                        onValueChange = { vm.onIntent(EffectsIntent.SetGain(band, it)) },
                        valueRange = -MAX_EQUALIZER_GAIN_DB..MAX_EQUALIZER_GAIN_DB,
                        modifier = Modifier.weight(1f),
                    )
                    Text(dbLabel(state.gains[band]), Modifier.width(64.dp), style = PlayerTheme.typography.mono)
                }
            }
        }
        Section("Loudness") {
            LabeledRow("Gain", labelWidth = 64.dp) {
                PlayerSlider(
                    value = state.loudnessDb,
                    onValueChange = { vm.onIntent(EffectsIntent.SetLoudness(it)) },
                    valueRange = 0f..MAX_LOUDNESS_GAIN_DB,
                    modifier = Modifier.weight(1f),
                )
                Text(dbLabel(state.loudnessDb), Modifier.width(64.dp), style = PlayerTheme.typography.mono)
            }
            Text(
                "Past 100 % volume, for quiet media.",
                color = PlayerTheme.colors.textMuted,
                style = PlayerTheme.typography.small,
            )
        }
        Section("Speed") {
            CheckboxRow("Keep the pitch at other speeds", state.preservesPitch) {
                vm.onIntent(EffectsIntent.SetPreservesPitch(it))
            }
        }
    }

    @Composable
    override fun menus(): List<MenuContribution> {
        val open = MenuAction("${descriptor.title}…", "Ctrl+E") { shell.send(ShellRequest.OpenTool(ID)) }
        return listOf(MenuContribution(Menu.Tools, listOf(open), order = descriptor.order)) +
            MenuContribution(Menu.Audio, listOf(null, open))
    }

    @Composable
    override fun keyHandler(): ((KeyEvent) -> Boolean) =
        handler@{ event ->
            val command = if (Platform.Current == Platform.MacOS) event.isMetaPressed else event.isCtrlPressed
            if (event.type != KeyEventType.KeyDown || !command || event.key != Key.E) return@handler false
            shell.send(ShellRequest.OpenTool(ID))
            true
        }

    companion object {
        val ID = FeatureId("tools.effects")
    }
}

private fun frequencyLabel(hz: Float): String = if (hz >= 1000f) "${(hz / 1000f).toInt()} kHz" else "${hz.toInt()} Hz"

private fun dbLabel(db: Float): String = "%+.1f dB".format(db)
