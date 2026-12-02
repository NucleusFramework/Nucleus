package dev.nucleusframework.player.core.menu

import androidx.compose.runtime.Immutable

/** The menus of the title bar, in their order. */
enum class Menu(
    val title: String,
) {
    Media("Media"),
    Playback("Playback"),
    Audio("Audio"),
    Video("Video"),
    Subtitle("Subtitle"),
    Tools("Tools"),
    View("View"),
}

/** An entry of a menu. */
@Immutable
data class MenuAction(
    val text: String,
    val shortcut: String? = null,
    val selected: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** What a feature adds to [menu]: [actions] (`null` draws a separator), placed by [order]. */
@Immutable
data class MenuContribution(
    val menu: Menu,
    val actions: List<MenuAction?>,
    val order: Int = 0,
)
