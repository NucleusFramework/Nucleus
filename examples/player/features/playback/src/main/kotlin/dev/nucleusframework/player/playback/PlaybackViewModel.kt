package dev.nucleusframework.player.playback

import androidx.lifecycle.ViewModel
import dev.nucleusframework.player.core.mvi.MviViewModel
import dev.nucleusframework.player.core.storage.SettingsStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey

/** Drives the player for the stage and the transport bar, which share it. */
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@Inject
class PlaybackViewModel(
    private val gateway: PlaybackGateway,
    settings: SettingsStore,
) : MviViewModel<PlaybackState, PlaybackIntent, PlaybackEvent, Nothing>(PlaybackState(), PlaybackReducer) {
    val player get() = gateway.player

    init {
        gateway.setVolume(settings.current.volume)
        launch { gateway.snapshots().collect { dispatch(PlaybackEvent.Observed(it)) } }
    }

    override suspend fun handle(intent: PlaybackIntent) {
        val state = state.value
        when (intent) {
            PlaybackIntent.TogglePlay -> gateway.togglePlay()
            PlaybackIntent.Stop -> gateway.stop()
            is PlaybackIntent.SeekDrag -> dispatch(PlaybackEvent.Dragged(intent.value))
            PlaybackIntent.SeekFinished -> {
                state.dragging?.let(gateway::seekTo)
                dispatch(PlaybackEvent.Dragged(null))
            }
            is PlaybackIntent.SkipBy -> gateway.skipBy(intent.millis)
            is PlaybackIntent.SetVolume -> {
                dispatch(PlaybackEvent.MuteChanged(null))
                gateway.setVolume(intent.volume.coerceIn(0f, 1f))
            }
            is PlaybackIntent.VolumeBy ->
                handle(PlaybackIntent.SetVolume((state.mutedFrom ?: state.snapshot.volume) + intent.delta))
            PlaybackIntent.ToggleMute ->
                if (state.muted) {
                    gateway.setVolume(state.mutedFrom ?: 1f)
                    dispatch(PlaybackEvent.MuteChanged(null))
                } else {
                    dispatch(PlaybackEvent.MuteChanged(state.snapshot.volume.takeIf { it > 0f } ?: 1f))
                    gateway.player.volume = 0f
                }
            is PlaybackIntent.SetSpeed -> gateway.setSpeed(intent.speed)
            PlaybackIntent.Next -> gateway.next()
            PlaybackIntent.Previous -> gateway.previous()
            PlaybackIntent.ToggleFullscreen -> gateway.toggleFullscreen()
            PlaybackIntent.DismissError -> gateway.clearError()
            PlaybackIntent.ToggleSidebar -> gateway.toggleSidebar()
        }
    }
}
