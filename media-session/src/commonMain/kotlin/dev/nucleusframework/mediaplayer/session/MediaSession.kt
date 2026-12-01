package dev.nucleusframework.mediaplayer.session

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.snapshotFlow
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.MediaPlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** What the system's media controls show: the item playing and where it stands. */
public data class SessionState(
    val title: String?,
    val artist: String?,
    val artworkUri: String?,
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val hasNext: Boolean,
    val hasPrevious: Boolean,
)

/** A command from the system's media controls (media keys, notification, lock screen, headset). */
public sealed interface SessionCommand {
    /** Play. */
    public data object Play : SessionCommand

    /** Pause. */
    public data object Pause : SessionCommand

    /** Play or pause, whichever it is not doing. */
    public data object Toggle : SessionCommand

    /** Pause and go back to the start. */
    public data object Stop : SessionCommand

    /** The next item. */
    public data object Next : SessionCommand

    /** The previous item, or the start of the current one. */
    public data object Previous : SessionCommand

    /** Seek to [positionMs]. */
    public data class SeekTo(
        val positionMs: Long,
    ) : SessionCommand

    /** Seek by [offsetMs] from where it stands (negative: back). */
    public data class SeekBy(
        val offsetMs: Long,
    ) : SessionCommand
}

/**
 * The system's media session of one player: the platform's own (Media3 `MediaSession`, the web's
 * `navigator.mediaSession`, SMTC / Now Playing / MPRIS through `media-control`, iOS's
 * `MPNowPlayingInfoCenter`). It shows [SessionState] and sends [SessionCommand]s.
 */
public interface PlatformMediaSession {
    /** Shows [state]. Called on every change. */
    public fun update(state: SessionState)

    /** Starts sending the platform's commands to [onCommand]. */
    public fun start(onCommand: (SessionCommand) -> Unit)

    /** Unregisters the session; nothing is sent afterwards. */
    public fun release()
}

/** The platform's media session (one per app on platforms that have a single one). */
public expect fun platformMediaSession(): PlatformMediaSession

/**
 * Binds [playback] to [session] until [MediaSessionBinding.close]: the item playing, its
 * position and whether it plays go to the system's media controls, their commands come back to
 * [playback].
 */
public class MediaSessionBinding(
    private val playback: MediaPlaybackState,
    private val session: PlatformMediaSession = platformMediaSession(),
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        session.start(::handle)
        scope.launch {
            snapshotFlow { stateOf(playback) }
                .distinctUntilChanged()
                .collect { session.update(it) }
        }
    }

    private fun handle(command: SessionCommand) {
        when (command) {
            SessionCommand.Play -> playback.play()
            SessionCommand.Pause -> playback.pause()
            SessionCommand.Toggle -> if (playback.isPlaying) playback.pause() else playback.play()
            SessionCommand.Stop -> playback.stop()
            SessionCommand.Next -> playback.next()
            SessionCommand.Previous -> playback.previous()
            is SessionCommand.SeekTo -> playback.seekToMillis(command.positionMs)
            is SessionCommand.SeekBy -> playback.seekToMillis(playback.positionMs + command.offsetMs)
        }
    }

    /** Stops showing the player and listening to the system's controls. */
    override fun close() {
        scope.cancel()
        session.release()
    }
}

internal fun stateOf(playback: MediaPlaybackState): SessionState {
    val item: MediaItem? = playback.playlist.getOrNull(playback.currentIndex)
    return SessionState(
        title = item?.title ?: playback.metadata.title ?: item?.uri?.substringAfterLast('/')?.substringBefore('?'),
        artist = item?.artist,
        artworkUri = item?.artworkUri,
        playing = playback.isPlaying,
        // Seconds are enough for the system's controls, which interpolate between updates.
        positionMs = playback.positionMs / SECOND * SECOND,
        durationMs = playback.durationMs,
        hasNext = playback.hasNext,
        hasPrevious = playback.currentIndex > 0,
    )
}

private const val SECOND = 1_000L

/**
 * Shows [playback] in the system's media controls while this is in the composition (see
 * [MediaSessionBinding]).
 */
@Composable
public fun MediaSessionEffect(playback: MediaPlaybackState) {
    DisposableEffect(playback) {
        val binding = MediaSessionBinding(playback)
        onDispose { binding.close() }
    }
}
