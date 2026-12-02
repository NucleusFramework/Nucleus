package dev.nucleusframework.player.app.shell

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import dev.nucleusframework.player.core.feature.FeatureId
import dev.nucleusframework.player.core.mvi.MviViewModel
import dev.nucleusframework.player.core.mvi.Reducer
import dev.nucleusframework.player.core.shell.ShellCommands
import dev.nucleusframework.player.core.shell.ShellRequest
import dev.nucleusframework.player.core.storage.SettingsStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey

enum class ThemeMode(
    val label: String,
) {
    System("Follow the system"),
    Light("Light"),
    Dark("Dark"),
}

@Immutable
data class ShellState(
    val sidebarVisible: Boolean = true,
    /** The tool windows open, in the order they were opened. */
    val openTools: List<FeatureId> = emptyList(),
    val theme: ThemeMode = ThemeMode.System,
)

sealed interface ShellIntent {
    data object ToggleSidebar : ShellIntent

    data class OpenTool(
        val id: FeatureId,
    ) : ShellIntent

    data class CloseTool(
        val id: FeatureId,
    ) : ShellIntent

    data class SetTheme(
        val theme: ThemeMode,
    ) : ShellIntent
}

sealed interface ShellEvent {
    data class SidebarShown(
        val visible: Boolean,
    ) : ShellEvent

    data class ToolOpened(
        val id: FeatureId,
    ) : ShellEvent

    data class ToolClosed(
        val id: FeatureId,
    ) : ShellEvent

    data class ThemeChanged(
        val theme: ThemeMode,
    ) : ShellEvent
}

object ShellReducer : Reducer<ShellState, ShellEvent> {
    override fun reduce(
        state: ShellState,
        event: ShellEvent,
    ): ShellState =
        when (event) {
            is ShellEvent.SidebarShown -> state.copy(sidebarVisible = event.visible)
            is ShellEvent.ToolOpened ->
                if (event.id in
                    state.openTools
                ) {
                    state
                } else {
                    state.copy(openTools = state.openTools + event.id)
                }
            is ShellEvent.ToolClosed -> state.copy(openTools = state.openTools - event.id)
            is ShellEvent.ThemeChanged -> state.copy(theme = event.theme)
        }
}

/** The shell's own state: the side pane, the tool windows, the theme; and the features' requests. */
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@Inject
class ShellViewModel(
    commands: ShellCommands,
    private val settings: SettingsStore,
) : MviViewModel<ShellState, ShellIntent, ShellEvent, Nothing>(
        ShellState(sidebarVisible = settings.current.sidebarVisible),
        ShellReducer,
    ) {
    init {
        launch {
            commands.requests.collect { request ->
                when (request) {
                    is ShellRequest.OpenTool -> onIntent(ShellIntent.OpenTool(request.feature))
                    is ShellRequest.CloseTool -> onIntent(ShellIntent.CloseTool(request.feature))
                    ShellRequest.ToggleSidebar -> onIntent(ShellIntent.ToggleSidebar)
                }
            }
        }
    }

    override suspend fun handle(intent: ShellIntent) {
        when (intent) {
            ShellIntent.ToggleSidebar -> {
                val visible = !state.value.sidebarVisible
                dispatch(ShellEvent.SidebarShown(visible))
                settings.update { it.copy(sidebarVisible = visible) }
            }
            is ShellIntent.OpenTool -> dispatch(ShellEvent.ToolOpened(intent.id))
            is ShellIntent.CloseTool -> dispatch(ShellEvent.ToolClosed(intent.id))
            is ShellIntent.SetTheme -> dispatch(ShellEvent.ThemeChanged(intent.theme))
        }
    }
}
