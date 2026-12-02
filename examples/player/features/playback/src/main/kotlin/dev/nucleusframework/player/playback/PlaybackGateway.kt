package dev.nucleusframework.player.playback

import androidx.compose.runtime.snapshotFlow
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.player.core.engine.PlayerEngine
import dev.nucleusframework.player.core.shell.ShellCommands
import dev.nucleusframework.player.core.shell.ShellRequest
import dev.nucleusframework.player.core.storage.SettingsStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged

/** What the transport and the stage need from the outside world. */
interface PlaybackGateway {
    /** The player whose picture the stage shows. */
    val player: VideoPlayerState

    fun snapshots(): Flow<PlaybackSnapshot>

    fun togglePlay()

    fun stop()

    fun seekTo(slider: Float)

    fun skipBy(millis: Long)

    fun setVolume(volume: Float)

    fun setSpeed(speed: Float)

    fun next()

    fun previous()

    fun toggleFullscreen()

    fun clearError()

    fun toggleSidebar()
}

/** What a failure means for the user, then the engine's own words. */
private fun describe(error: VideoPlayerError): String =
    when (error) {
        is VideoPlayerError.SourceError -> "The file or address cannot be read: ${error.message}"
        is VideoPlayerError.NetworkError -> "The network failed: ${error.message}"
        is VideoPlayerError.CodecError -> "No decoder for this format: ${error.message}"
        is VideoPlayerError.UnknownError -> error.message
    }

@ContributesBinding(AppScope::class)
@Inject
class PlayerPlaybackGateway(
    private val engine: PlayerEngine,
    private val settings: SettingsStore,
    private val shell: ShellCommands,
) : PlaybackGateway {
    override val player: VideoPlayerState get() = engine.player

    override fun snapshots(): Flow<PlaybackSnapshot> =
        snapshotFlow {
            val p = engine.player
            PlaybackSnapshot(
                hasMedia = p.hasMedia,
                isPlaying = p.isPlaying,
                isLoading = p.isLoading,
                title = p.playlist.getOrNull(p.currentIndex)?.title ?: p.metadata.title,
                positionMs = (p.currentTime * 1000).toLong(),
                durationMs = (p.duration * 1000).toLong(),
                slider = p.sliderPos,
                volume = p.volume,
                speed = p.playbackSpeed,
                isLive = p.isLive,
                isFullscreen = p.isFullscreen,
                error = p.error?.let(::describe),
                playlistSize = p.playlist.size,
            )
        }.distinctUntilChanged()

    override fun togglePlay() {
        val p = engine.player
        if (p.isPlaying) {
            p.pause()
        } else if (p.hasMedia) {
            p.play()
        }
    }

    override fun stop() = engine.player.stop()

    override fun seekTo(slider: Float) = engine.player.seekTo(slider)

    override fun skipBy(millis: Long) {
        val p = engine.player
        if (!p.hasMedia || p.duration <= 0) return
        val target = (p.currentTime * 1000 + millis).coerceIn(0.0, p.duration * 1000)
        p.playback.seekToMillis(target.toLong())
    }

    override fun setVolume(volume: Float) {
        engine.player.volume = volume
        settings.update { it.copy(volume = volume) }
    }

    override fun setSpeed(speed: Float) {
        engine.player.playbackSpeed = speed
    }

    override fun next() = engine.player.next()

    override fun previous() = engine.player.previous()

    override fun toggleFullscreen() = engine.player.toggleFullscreen()

    override fun clearError() = engine.player.clearError()

    override fun toggleSidebar() = shell.send(ShellRequest.ToggleSidebar)
}
