package dev.nucleusframework.player.app.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import dev.nucleusframework.application.NucleusApplicationScope
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.darkmodedetector.isSystemInDarkMode
import dev.nucleusframework.player.app.PlayerGraph
import dev.nucleusframework.player.core.feature.Feature
import dev.nucleusframework.player.core.feature.Slot
import dev.nucleusframework.player.core.menu.Menu
import dev.nucleusframework.player.core.menu.MenuAction
import dev.nucleusframework.player.core.menu.MenuContribution
import dev.nucleusframework.player.designsystem.HorizontalDivider
import dev.nucleusframework.player.designsystem.PlayerTheme
import dev.nucleusframework.player.designsystem.PlayerTitleBar
import dev.nucleusframework.player.designsystem.PlayerWindow
import dev.nucleusframework.player.designsystem.PlayerWindowAppearance
import dev.nucleusframework.player.designsystem.TitleBarMenu
import dev.nucleusframework.player.designsystem.ToolWindow
import dev.nucleusframework.player.designsystem.VerticalDivider
import dev.nucleusframework.player.playlist.PlaylistViewModel
import dev.nucleusframework.window.tao.LocalTaoWindow
import dev.zacsweers.metrox.viewmodel.LocalMetroViewModelFactory
import dev.zacsweers.metrox.viewmodel.metroViewModel

/**
 * The player: one main window (title bar menus over the stage and the transport bar, the side
 * pane beside them) and a window per open tool. Each feature is placed by its slot; the menus
 * and shortcuts are what the features contribute, plus the shell's own (View, Quit).
 */
@Composable
fun NucleusApplicationScope.PlayerApp(
    graph: PlayerGraph,
    launchMedia: List<String>,
) {
    val rootOwner =
        remember {
            object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore()
            }
        }
    CompositionLocalProvider(
        LocalMetroViewModelFactory provides graph.metroViewModelFactory,
        LocalViewModelStoreOwner provides rootOwner,
    ) {
        val shell = metroViewModel<ShellViewModel>()
        val state by shell.state.collectAsState()
        val playlist = metroViewModel<PlaylistViewModel>()
        LaunchedEffect(Unit) { playlist.openAtLaunch(launchMedia) }

        // Every way out goes through here: the player stops before the app does.
        val quit = {
            graph.engine.release()
            exitApplication()
        }
        DisposableEffect(Unit) { onDispose { graph.engine.release() } }

        val features = remember(graph) { graph.features.sortedBy { it.descriptor.order } }
        val bySlot = remember(features) { features.groupBy { it.descriptor.slot } }
        val isDark =
            when (state.theme) {
                ThemeMode.System -> isSystemInDarkMode()
                ThemeMode.Dark -> true
                ThemeMode.Light -> false
            }

        PlayerTheme(isDark = isDark) {
            val keyHandlers = features.mapNotNull { it.keyHandler() }
            val contributions = features.flatMap { it.menus() } + shellMenus(state, shell, quit)
            PlayerWindow(
                title = "Nucleus Player",
                onCloseRequest = quit,
                state =
                    rememberWindowState(
                        size = DpSize(1180.dp, 720.dp),
                        position = WindowPosition.Aligned(Alignment.Center),
                    ),
                minimumSize = DpSize(640.dp, 400.dp),
                onPreviewKeyEvent = { event ->
                    shellShortcut(event, shell, quit) ||
                        keyHandlers.any { it(event) }
                },
            ) {
                PlayerWindowAppearance()
                // A main window destroyed without a close request (xkill, a lost display connection)
                // still ends the app, rather than leaving the sound playing with no window.
                val window = LocalTaoWindow.current
                LaunchedEffect(window) { window?.onDestroyed(quit) }
                Column(Modifier.fillMaxSize()) {
                    PlayerTitleBar("Nucleus Player") {
                        Menu.entries.forEach { menu ->
                            val actions =
                                contributions
                                    .filter { it.menu == menu }
                                    .sortedBy { it.order }
                                    .flatMap { it.actions }
                                    .trimSeparators()
                            if (actions.isNotEmpty()) TitleBarMenu(menu.title, actions)
                        }
                    }
                    HorizontalDivider()
                    Row(Modifier.weight(1f)) {
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            Box(
                                Modifier.weight(1f),
                            ) { bySlot[Slot.Stage].orEmpty().forEach { key(it.descriptor.id) { it.Content() } } }
                            HorizontalDivider()
                            bySlot[Slot.Controls].orEmpty().forEach { key(it.descriptor.id) { it.Content() } }
                        }
                        if (state.sidebarVisible) {
                            VerticalDivider()
                            Box(Modifier.width(320.dp).fillMaxHeight()) {
                                bySlot[Slot.Sidebar].orEmpty().forEach { key(it.descriptor.id) { it.Content() } }
                            }
                        }
                    }
                }
            }

            // Nothing on screen, for as long as the app runs.
            bySlot[Slot.Background].orEmpty().forEach { key(it.descriptor.id) { it.Content() } }

            val tools = bySlot[Slot.Tool].orEmpty().associateBy { it.descriptor.id }
            state.openTools.forEach { id ->
                val feature: Feature = tools[id] ?: return@forEach
                key(id) {
                    ToolWindow(
                        feature.descriptor.title,
                        onCloseRequest = { shell.onIntent(ShellIntent.CloseTool(id)) },
                    ) {
                        feature.Content()
                    }
                }
            }
        }
    }
}

/** The shell's own entries: Quit, the side pane, the theme. */
private fun shellMenus(
    state: ShellState,
    shell: ShellViewModel,
    quit: () -> Unit,
): List<MenuContribution> {
    val command = if (Platform.Current == Platform.MacOS) "⌘" else "Ctrl+"
    return listOf(
        MenuContribution(
            Menu.Media,
            listOf(null, MenuAction("Quit", "${command}Q", onClick = quit)),
            order = Int.MAX_VALUE,
        ),
        MenuContribution(
            Menu.View,
            listOf(
                MenuAction(
                    "Playlist",
                    "${command}L",
                    selected = state.sidebarVisible,
                ) { shell.onIntent(ShellIntent.ToggleSidebar) },
                null,
            ) +
                ThemeMode.entries.map { mode ->
                    MenuAction(
                        mode.label,
                        selected = state.theme == mode,
                    ) { shell.onIntent(ShellIntent.SetTheme(mode)) }
                },
        ),
    )
}

private fun shellShortcut(
    event: KeyEvent,
    shell: ShellViewModel,
    quit: () -> Unit,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val command = if (Platform.Current == Platform.MacOS) event.isMetaPressed else event.isCtrlPressed
    when {
        command && event.key == Key.L -> shell.onIntent(ShellIntent.ToggleSidebar)
        command && event.key == Key.Q -> quit()
        else -> return false
    }
    return true
}

/** No separator first, last or twice in a row once contributions are joined. */
private fun List<MenuAction?>.trimSeparators(): List<MenuAction?> {
    val out = mutableListOf<MenuAction?>()
    for (item in this) {
        if (item == null && (out.isEmpty() || out.last() == null)) continue
        out += item
    }
    if (out.lastOrNull() == null && out.isNotEmpty()) out.removeAt(out.lastIndex)
    return out
}
