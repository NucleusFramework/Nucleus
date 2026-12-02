package dev.nucleusframework.player.playback

import androidx.compose.runtime.Immutable
import dev.nucleusframework.player.core.mvi.Reducer

/** What the player shows and plays, read from the engine. */
@Immutable
data class PlaybackSnapshot(
    val hasMedia: Boolean = false,
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val title: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    /** 0..1000, as `VideoPlayerState.sliderPos`. */
    val slider: Float = 0f,
    val volume: Float = 1f,
    val speed: Float = 1f,
    val isLive: Boolean = false,
    val isFullscreen: Boolean = false,
    val error: String? = null,
    val playlistSize: Int = 0,
)

@Immutable
data class PlaybackState(
    val snapshot: PlaybackSnapshot = PlaybackSnapshot(),
    /** The slider while the user drags it: playback keeps its own position meanwhile. */
    val dragging: Float? = null,
    /** The volume to restore when unmuting; null while not muted. */
    val mutedFrom: Float? = null,
) {
    val muted: Boolean get() = mutedFrom != null
    val slider: Float get() = dragging ?: snapshot.slider
}

sealed interface PlaybackIntent {
    data object TogglePlay : PlaybackIntent

    data object Stop : PlaybackIntent

    /** The user moves the slider ([value] in 0..1000); the seek happens on [SeekFinished]. */
    data class SeekDrag(
        val value: Float,
    ) : PlaybackIntent

    data object SeekFinished : PlaybackIntent

    data class SkipBy(
        val millis: Long,
    ) : PlaybackIntent

    data class SetVolume(
        val volume: Float,
    ) : PlaybackIntent

    data class VolumeBy(
        val delta: Float,
    ) : PlaybackIntent

    data object ToggleMute : PlaybackIntent

    data class SetSpeed(
        val speed: Float,
    ) : PlaybackIntent

    data object Next : PlaybackIntent

    data object Previous : PlaybackIntent

    data object ToggleFullscreen : PlaybackIntent

    data object DismissError : PlaybackIntent

    data object ToggleSidebar : PlaybackIntent
}

sealed interface PlaybackEvent {
    data class Observed(
        val snapshot: PlaybackSnapshot,
    ) : PlaybackEvent

    data class Dragged(
        val value: Float?,
    ) : PlaybackEvent

    data class MuteChanged(
        val restoreTo: Float?,
    ) : PlaybackEvent
}

object PlaybackReducer : Reducer<PlaybackState, PlaybackEvent> {
    override fun reduce(
        state: PlaybackState,
        event: PlaybackEvent,
    ): PlaybackState =
        when (event) {
            is PlaybackEvent.Observed -> state.copy(snapshot = event.snapshot)
            is PlaybackEvent.Dragged -> state.copy(dragging = event.value)
            is PlaybackEvent.MuteChanged -> state.copy(mutedFrom = event.restoreTo)
        }
}

/** Speeds offered by the transport bar and the Playback menu. */
val PLAYBACK_SPEEDS: List<Float> = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

/** `m:ss` or `h:mm:ss`. */
fun formatTime(millis: Long): String {
    val total = (millis / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
