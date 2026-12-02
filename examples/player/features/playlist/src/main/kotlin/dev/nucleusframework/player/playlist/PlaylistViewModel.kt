package dev.nucleusframework.player.playlist

import androidx.lifecycle.ViewModel
import dev.nucleusframework.mediaplayer.RepeatMode
import dev.nucleusframework.player.core.mvi.MviViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import java.io.File

private const val MAX_RECENT_URLS = 10

/**
 * The playlist: what is queued, which item plays, repeat and shuffle, and the network streams
 * opened lately. It is saved on every change and given back to the player at launch, paused.
 */
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@Inject
class PlaylistViewModel(
    private val gateway: PlaylistGateway,
) : MviViewModel<PlaylistState, PlaylistIntent, PlaylistEvent, Nothing>(PlaylistState(), PlaylistReducer) {
    init {
        restore()
        launch { gateway.currentIndex().collect { dispatch(PlaylistEvent.CurrentChanged(it)) } }
    }

    /** Media handed over at launch (command line, file association): played at once. */
    fun openAtLaunch(paths: List<String>) {
        val entries = paths.mapNotNull(::entryFor)
        if (entries.isNotEmpty()) replace(entries, play = true)
    }

    override suspend fun handle(intent: PlaylistIntent) {
        val state = state.value
        when (intent) {
            PlaylistIntent.OpenFiles -> {
                val picked = io { gateway.pickMedia() }.mapNotNull(::entryFor)
                if (picked.isNotEmpty()) replace(picked, play = true)
            }
            PlaylistIntent.AddFiles -> append(io { gateway.pickMedia() }.mapNotNull(::entryFor))
            PlaylistIntent.ShowOpenUrl -> gateway.showOpenUrl()
            is PlaylistIntent.EditUrl -> dispatch(PlaylistEvent.UrlEdited(intent.text))
            is PlaylistIntent.OpenUrl -> {
                val url = (intent.url ?: state.urlInput).trim()
                val entry = entryFor(url) ?: return
                remember(url)
                if (intent.append) append(listOf(entry)) else replace(listOf(entry), play = true)
                dispatch(PlaylistEvent.UrlEdited(""))
                gateway.hideOpenUrl()
            }
            PlaylistIntent.CancelUrl -> gateway.hideOpenUrl()
            is PlaylistIntent.PlayAt -> {
                if (intent.index !in state.items.indices) return
                gateway.load(state.items, intent.index, play = true)
                dispatch(PlaylistEvent.CurrentChanged(intent.index))
                persist(state.items, intent.index)
            }
            is PlaylistIntent.Select -> dispatch(PlaylistEvent.Selected(intent.index))
            is PlaylistIntent.Remove -> remove(intent.index)
            is PlaylistIntent.Move -> move(intent.index, intent.by)
            PlaylistIntent.Clear -> {
                gateway.stop()
                commit(emptyList(), -1)
            }
            PlaylistIntent.CycleRepeat -> {
                val next = RepeatMode.entries[(state.repeat.ordinal + 1) % RepeatMode.entries.size]
                setModes(next, state.shuffle)
            }
            PlaylistIntent.ToggleShuffle -> setModes(state.repeat, !state.shuffle)
        }
    }

    private fun restore() {
        val saved = gateway.saved
        val repeat = runCatching { RepeatMode.valueOf(saved.repeat) }.getOrDefault(RepeatMode.OFF)
        dispatch(PlaylistEvent.RecentsChanged(saved.recentUrls))
        setModes(repeat, saved.shuffle)
        // Files deleted since are dropped; streams are kept.
        val items = saved.playlist.filter { it.contains("://") || File(it).exists() }.mapNotNull(::entryFor)
        if (items.isEmpty()) return
        val index = saved.currentIndex.coerceIn(items.indices)
        // Given back paused: launching the player does not start the sound.
        gateway.load(items, index, play = false)
        dispatch(PlaylistEvent.ItemsChanged(items, index))
    }

    private fun replace(
        entries: List<PlaylistEntry>,
        play: Boolean,
    ) {
        gateway.load(entries, 0, play)
        commit(entries, 0)
    }

    private fun append(entries: List<PlaylistEntry>) {
        if (entries.isEmpty()) return
        val state = state.value
        if (state.items.isEmpty() || state.current !in state.items.indices) {
            replace(entries, play = true)
            return
        }
        val items = state.items + entries
        gateway.replaceKeepingCurrent(items, state.current)
        commit(items, state.current)
    }

    private fun remove(index: Int) {
        val state = state.value
        if (index !in state.items.indices) return
        val items = state.items.toMutableList().apply { removeAt(index) }
        when {
            items.isEmpty() -> {
                gateway.stop()
                commit(items, -1)
            }
            index == state.current -> {
                // The item playing goes: the one after it takes its place.
                val next = index.coerceAtMost(items.lastIndex)
                gateway.load(items, next, play = true)
                commit(items, next)
            }
            else -> {
                val current = if (index < state.current) state.current - 1 else state.current
                gateway.replaceKeepingCurrent(items, current)
                commit(items, current)
            }
        }
    }

    private fun move(
        index: Int,
        by: Int,
    ) {
        val state = state.value
        val target = index + by
        if (index !in state.items.indices || target !in state.items.indices) return
        val items = state.items.toMutableList().apply { add(target, removeAt(index)) }
        val current =
            when (state.current) {
                index -> target
                target -> index
                else -> state.current
            }
        gateway.replaceKeepingCurrent(items, current)
        commit(items, current)
        dispatch(PlaylistEvent.Selected(target))
    }

    private fun setModes(
        repeat: RepeatMode,
        shuffle: Boolean,
    ) {
        gateway.setModes(repeat, shuffle)
        dispatch(PlaylistEvent.ModeChanged(repeat, shuffle))
        gateway.save { it.copy(repeat = repeat.name, shuffle = shuffle) }
    }

    private fun commit(
        items: List<PlaylistEntry>,
        current: Int,
    ) {
        dispatch(PlaylistEvent.ItemsChanged(items, current))
        persist(items, current)
    }

    private fun persist(
        items: List<PlaylistEntry>,
        current: Int,
    ) {
        gateway.save { it.copy(playlist = items.map { e -> e.uri }, currentIndex = current.coerceAtLeast(0)) }
    }

    private fun remember(url: String) {
        val recents = (listOf(url) + state.value.recentUrls.filter { it != url }).take(MAX_RECENT_URLS)
        dispatch(PlaylistEvent.RecentsChanged(recents))
        gateway.save { it.copy(recentUrls = recents) }
    }

    /** A playlist entry for a path or a URL, or null for something that is neither. */
    private fun entryFor(input: String): PlaylistEntry? {
        val text = input.trim()
        if (text.isEmpty()) return null
        val hasScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]+://").containsMatchIn(text)
        if (!hasScheme && !File(text).isAbsolute) return null
        return PlaylistEntry(text, titleOf(text))
    }
}
