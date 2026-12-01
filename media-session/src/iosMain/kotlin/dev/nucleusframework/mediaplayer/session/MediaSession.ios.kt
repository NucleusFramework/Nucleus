package dev.nucleusframework.mediaplayer.session

import platform.MediaPlayer.MPChangePlaybackPositionCommandEvent
import platform.MediaPlayer.MPMediaItemPropertyArtist
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoPropertyElapsedPlaybackTime
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRemoteCommandHandlerStatusSuccess

/** iOS: Now Playing (`MPNowPlayingInfoCenter`) and the remote commands (`MPRemoteCommandCenter`). */
public actual fun platformMediaSession(): PlatformMediaSession = IosMediaSession()

internal class IosMediaSession : PlatformMediaSession {
    private val targets = mutableListOf<Pair<platform.MediaPlayer.MPRemoteCommand, Any>>()

    override fun update(state: SessionState) {
        MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo =
            mapOf<Any?, Any?>(
                MPMediaItemPropertyTitle to state.title,
                MPMediaItemPropertyArtist to state.artist,
                MPMediaItemPropertyPlaybackDuration to state.durationMs / MILLIS,
                MPNowPlayingInfoPropertyElapsedPlaybackTime to state.positionMs / MILLIS,
                MPNowPlayingInfoPropertyPlaybackRate to if (state.playing) 1.0 else 0.0,
            )
    }

    override fun start(onCommand: (SessionCommand) -> Unit) {
        val center = MPRemoteCommandCenter.sharedCommandCenter()

        fun on(
            command: platform.MediaPlayer.MPRemoteCommand,
            sessionCommand: SessionCommand,
        ) {
            targets +=
                command to
                command.addTargetWithHandler {
                    onCommand(sessionCommand)
                    MPRemoteCommandHandlerStatusSuccess
                }
        }
        on(center.playCommand, SessionCommand.Play)
        on(center.pauseCommand, SessionCommand.Pause)
        on(center.togglePlayPauseCommand, SessionCommand.Toggle)
        on(center.stopCommand, SessionCommand.Stop)
        on(center.nextTrackCommand, SessionCommand.Next)
        on(center.previousTrackCommand, SessionCommand.Previous)
        targets +=
            center.changePlaybackPositionCommand to
            center.changePlaybackPositionCommand.addTargetWithHandler { event ->
                (event as? MPChangePlaybackPositionCommandEvent)?.let {
                    onCommand(SessionCommand.SeekTo((it.positionTime * MILLIS).toLong()))
                }
                MPRemoteCommandHandlerStatusSuccess
            }
    }

    override fun release() {
        targets.forEach { (command, target) -> command.removeTarget(target) }
        targets.clear()
        MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo = null
    }
}

private const val MILLIS = 1000.0
