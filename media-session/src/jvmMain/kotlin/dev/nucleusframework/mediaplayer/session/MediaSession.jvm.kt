package dev.nucleusframework.mediaplayer.session

import dev.nucleusframework.media.control.MediaControlEvent
import dev.nucleusframework.media.control.MediaControlService
import dev.nucleusframework.media.control.MediaMetadata
import dev.nucleusframework.media.control.MediaPlaybackStatus
import dev.nucleusframework.media.control.MediaPlaybackState as ControlState

/** Desktop: SMTC on Windows, Now Playing on macOS, MPRIS on Linux, through `media-control`. */
public actual fun platformMediaSession(): PlatformMediaSession = DesktopMediaSession()

/** One per app on every desktop OS: the latest binding wins. */
internal class DesktopMediaSession : PlatformMediaSession {
    private var shown: MediaMetadata? = null

    override fun update(state: SessionState) {
        val metadata =
            MediaMetadata(state.title, state.artist, null, state.artworkUri, state.durationMs.takeIf { it > 0 })
        if (metadata != shown) {
            shown = metadata
            MediaControlService.setMetadata(metadata)
        }
        MediaControlService.setPlaybackState(
            ControlState(
                if (state.playing) MediaPlaybackStatus.PLAYING else MediaPlaybackStatus.PAUSED,
                state.positionMs,
            ),
        )
    }

    override fun start(onCommand: (SessionCommand) -> Unit) {
        if (!MediaControlService.isAvailable()) return
        // The app's identity first: on Linux it is the MPRIS bus name (org.mpris.MediaPlayer2.<app id>),
        // without which the registration fails and the system's controls never see the player.
        MediaControlService.configure()
        MediaControlService.attach { event ->
            when (event) {
                MediaControlEvent.Play -> onCommand(SessionCommand.Play)
                MediaControlEvent.Pause -> onCommand(SessionCommand.Pause)
                MediaControlEvent.Toggle -> onCommand(SessionCommand.Toggle)
                MediaControlEvent.Stop -> onCommand(SessionCommand.Stop)
                MediaControlEvent.Next -> onCommand(SessionCommand.Next)
                MediaControlEvent.Previous -> onCommand(SessionCommand.Previous)
                is MediaControlEvent.SetPosition -> onCommand(SessionCommand.SeekTo(event.positionMs))
                is MediaControlEvent.SeekBy -> onCommand(SessionCommand.SeekBy(event.offsetMs))
                else -> Unit
            }
        }
    }

    override fun release() {
        MediaControlService.detach()
    }
}
