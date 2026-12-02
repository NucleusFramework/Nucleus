package dev.nucleusframework.player.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.application.NucleusApplicationScope
import dev.nucleusframework.application.NucleusDecoratedWindowScope
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.player.core.menu.MenuAction
import dev.nucleusframework.window.DecoratedWindowScope
import dev.nucleusframework.window.TitleBarScope
import dev.nucleusframework.window.WindowAppearance
import dev.nucleusframework.window.WindowAppearanceMode
import dev.nucleusframework.window.WindowBackground
import dev.nucleusframework.window.jewel.JewelDecoratedWindow
import dev.nucleusframework.window.jewel.JewelTitleBar
import org.jetbrains.jewel.ui.component.Text as JewelText

/** Side of the title bar where window actions go: away from the OS window controls. */
val TitleBarScope.actionsAlignment: Alignment.Horizontal
    get() = if (Platform.Current == Platform.MacOS) Alignment.End else Alignment.Start

/** A decorated window in the player's style (Jewel window and title bar styling). */
@Suppress("LongParameterList")
@Composable
fun NucleusApplicationScope.PlayerWindow(
    title: String,
    onCloseRequest: () -> Unit,
    state: WindowState = rememberWindowState(size = DpSize(960.dp, 600.dp)),
    minimumSize: DpSize? = DpSize(480.dp, 320.dp),
    resizable: Boolean = true,
    onPreviewKeyEvent: (KeyEvent) -> Boolean = { false },
    content: @Composable NucleusDecoratedWindowScope.() -> Unit,
) {
    JewelDecoratedWindow(
        onCloseRequest = onCloseRequest,
        state = state,
        title = title,
        resizable = resizable,
        minimumSize = minimumSize,
        onPreviewKeyEvent = onPreviewKeyEvent,
        content = content,
    )
}

/** Window background and light/dark appearance taken from the player theme. */
@Composable
fun DecoratedWindowScope.PlayerWindowAppearance() {
    WindowBackground(PlayerTheme.colors.panel)
    WindowAppearance(if (PlayerTheme.colors.isDark) WindowAppearanceMode.Dark else WindowAppearanceMode.Light)
}

/** IntelliJ's title bar: [menus] on the actions side, [title] centred. */
@Composable
fun DecoratedWindowScope.PlayerTitleBar(
    title: String,
    menus: @Composable TitleBarScope.() -> Unit = {},
) {
    JewelTitleBar { _ ->
        Row(
            Modifier.align(actionsAlignment).padding(horizontal = PlayerDimens.gap),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            menus()
        }
        JewelText(
            title,
            Modifier.align(Alignment.CenterHorizontally),
            style = PlayerTheme.typography.heading,
            maxLines = 1,
        )
    }
}

/**
 * A menu of the title bar (Media, Playback…): a label that opens [items] below it. The press
 * goes through `titleBarClickable`, so it lands where the drag region would swallow a click.
 */
@Composable
fun TitleBarScope.TitleBarMenu(
    text: String,
    items: List<MenuAction?>,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        val colors = PlayerTheme.colors
        Box(
            Modifier
                .background(
                    if (expanded) colors.raised else androidx.compose.ui.graphics.Color.Transparent,
                    PlayerShape,
                ).titleBarClickable { expanded = !expanded }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            JewelText(text)
        }
        PopupMenu(expanded, items) { expanded = false }
    }
}

/** A tool window (effects, tracks, media information): title bar over a padded pane. */
@Composable
fun NucleusApplicationScope.ToolWindow(
    title: String,
    onCloseRequest: () -> Unit,
    size: DpSize = DpSize(460.dp, 520.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    PlayerWindow(
        title = title,
        onCloseRequest = onCloseRequest,
        state = rememberWindowState(size = size),
        minimumSize = DpSize(360.dp, 280.dp),
    ) {
        PlayerWindowAppearance()
        Column(Modifier.fillMaxSize()) {
            PlayerTitleBar(title)
            HorizontalDivider()
            Pane(Modifier.weight(1f), content = content)
        }
    }
}

/** A padded, scrollable surface: the body of a tool window or of the side pane. */
@Composable
fun Pane(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier.fillMaxSize().background(PlayerTheme.colors.background)) {
        org.jetbrains.jewel.ui.component.VerticallyScrollableContainer(Modifier.fillMaxSize()) {
            Column(
                Modifier.padding(PlayerDimens.page),
                verticalArrangement = Arrangement.spacedBy(PlayerDimens.page),
                content = content,
            )
        }
    }
}
