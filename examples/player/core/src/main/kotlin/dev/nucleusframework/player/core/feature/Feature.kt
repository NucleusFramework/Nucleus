package dev.nucleusframework.player.core.feature

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.KeyEvent
import dev.nucleusframework.player.core.menu.MenuContribution

/** Stable identifier of a feature, used by the shell and by [dev.nucleusframework.player.core.shell.ShellCommands]. */
@JvmInline
value class FeatureId(
    val value: String,
)

/** Where the shell places a feature. */
enum class Slot {
    /** The picture: the middle of the main window. */
    Stage,

    /** Under the stage: the transport bar. */
    Controls,

    /** The side pane (toggled from the View menu). */
    Sidebar,

    /** A window of its own, opened from a menu (effects, tracks, media information). */
    Tool,

    /** Nothing on screen: composed for as long as the app runs (the system's media session). */
    Background,
}

data class FeatureDescriptor(
    val id: FeatureId,
    val title: String,
    val slot: Slot,
    /** Order among the features of the same slot; the lowest first. */
    val order: Int = 0,
)

/**
 * A piece of the player, as a probe is a piece of the Lab: Contract (state, intents, events),
 * Gateway (what it needs from the outside, `@ContributesBinding`), ViewModel
 * (`@ViewModelKey @ContributesIntoMap`) and this entry point (`@ContributesIntoSet`). The app
 * only assembles the graph and places each feature in its [Slot].
 */
interface Feature {
    val descriptor: FeatureDescriptor

    @Composable
    fun Content()

    /**
     * The feature's keyboard shortcuts, asked once per composition of the main window: a handler
     * that returns true for a key it consumed, or null for none.
     */
    @Composable
    fun keyHandler(): ((KeyEvent) -> Boolean)? = null

    /** The entries this feature adds to the title bar's menus. */
    @Composable
    fun menus(): List<MenuContribution> = emptyList()
}
