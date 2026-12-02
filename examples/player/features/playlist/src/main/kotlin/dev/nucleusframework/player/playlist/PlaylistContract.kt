package dev.nucleusframework.player.playlist

import androidx.compose.runtime.Immutable
import dev.nucleusframework.mediaplayer.RepeatMode
import dev.nucleusframework.player.core.mvi.Reducer

@Immutable
data class PlaylistEntry(
    val uri: String,
    val title: String,
)

@Immutable
data class PlaylistState(
    val items: List<PlaylistEntry> = emptyList(),
    /** The item the player has, or -1. */
    val current: Int = -1,
    val selected: Int = -1,
    val repeat: RepeatMode = RepeatMode.OFF,
    val shuffle: Boolean = false,
    val urlInput: String = "",
    val recentUrls: List<String> = emptyList(),
)

sealed interface PlaylistIntent {
    /** Picks files and plays them, replacing the playlist. */
    data object OpenFiles : PlaylistIntent

    /** Picks files and appends them. */
    data object AddFiles : PlaylistIntent

    data object ShowOpenUrl : PlaylistIntent

    data class EditUrl(
        val text: String,
    ) : PlaylistIntent

    /** Plays the URL typed (or [url]), replacing the playlist; [append] adds it instead. */
    data class OpenUrl(
        val url: String? = null,
        val append: Boolean = false,
    ) : PlaylistIntent

    data object CancelUrl : PlaylistIntent

    data class PlayAt(
        val index: Int,
    ) : PlaylistIntent

    data class Select(
        val index: Int,
    ) : PlaylistIntent

    data class Remove(
        val index: Int,
    ) : PlaylistIntent

    data class Move(
        val index: Int,
        val by: Int,
    ) : PlaylistIntent

    data object Clear : PlaylistIntent

    data object CycleRepeat : PlaylistIntent

    data object ToggleShuffle : PlaylistIntent
}

sealed interface PlaylistEvent {
    data class ItemsChanged(
        val items: List<PlaylistEntry>,
        val current: Int,
    ) : PlaylistEvent

    data class CurrentChanged(
        val index: Int,
    ) : PlaylistEvent

    data class Selected(
        val index: Int,
    ) : PlaylistEvent

    data class ModeChanged(
        val repeat: RepeatMode,
        val shuffle: Boolean,
    ) : PlaylistEvent

    data class UrlEdited(
        val text: String,
    ) : PlaylistEvent

    data class RecentsChanged(
        val urls: List<String>,
    ) : PlaylistEvent
}

object PlaylistReducer : Reducer<PlaylistState, PlaylistEvent> {
    override fun reduce(
        state: PlaylistState,
        event: PlaylistEvent,
    ): PlaylistState =
        when (event) {
            is PlaylistEvent.ItemsChanged ->
                state.copy(
                    items = event.items,
                    current = event.current,
                    selected = state.selected.coerceAtMost(event.items.lastIndex),
                )
            is PlaylistEvent.CurrentChanged -> state.copy(current = event.index)
            is PlaylistEvent.Selected -> state.copy(selected = event.index)
            is PlaylistEvent.ModeChanged -> state.copy(repeat = event.repeat, shuffle = event.shuffle)
            is PlaylistEvent.UrlEdited -> state.copy(urlInput = event.text)
            is PlaylistEvent.RecentsChanged -> state.copy(recentUrls = event.urls)
        }
}

/** The name shown for [uri]: its last path segment, decoded, without a query. */
fun titleOf(uri: String): String {
    val path = uri.substringBefore('?').substringBefore('#').trimEnd('/')
    val last = path.substringAfterLast('/').substringAfterLast('\\')
    return runCatching { java.net.URLDecoder.decode(last, Charsets.UTF_8) }.getOrDefault(last).ifEmpty { uri }
}
