package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import dev.nucleusframework.mediaplayer.util.DEFAULT_ASPECT_RATIO
import io.github.vinceglb.filekit.PlatformFile

/**
 * The [VideoPlayerState] of every platform: media-engine's [MediaPlaybackState] (every playback
 * behaviour, identical across platforms) plus what only a video player has: the aspect ratio,
 * fullscreen and subtitles. Platforms add picture-in-picture on top.
 */
@Stable
public open class DefaultVideoPlayerState internal constructor(
    override val playback: MediaPlaybackState,
) : VideoPlayerState {
    final override val hasMedia: Boolean get() = playback.hasMedia
    final override val isPlaying: Boolean get() = playback.isPlaying
    final override val isLoading: Boolean get() = playback.isLoading
    final override val error: VideoPlayerError? get() = playback.error
    final override val currentTime: Double get() = playback.currentTime
    final override val duration: Double get() = playback.duration
    final override val metadata: VideoMetadata get() = playback.metadata
    final override val positionText: String get() = playback.positionText
    final override val durationText: String get() = playback.durationText

    final override val aspectRatio: Float
        get() {
            val w = playback.videoWidth
            val h = playback.videoHeight
            return if (w > 0 && h > 0) w.toFloat() / h else DEFAULT_ASPECT_RATIO
        }

    override var sliderPos: Float
        get() = playback.sliderPos
        set(value) {
            playback.sliderPos = value
        }

    override var userDragging: Boolean
        get() = playback.userDragging
        set(value) {
            playback.userDragging = value
        }

    override var loop: Boolean
        get() = playback.loop
        set(value) {
            playback.loop = value
        }

    override var volume: Float
        get() = playback.volume
        set(value) {
            playback.volume = value
        }

    override var playbackSpeed: Float
        get() = playback.playbackSpeed
        set(value) {
            playback.playbackSpeed = value
        }

    final override val isBufferedRangeSupported: Boolean get() = playback.isBufferedRangeSupported
    final override val bufferedRanges: List<BufferedRange> get() = playback.bufferedRanges

    override val stats: PlaybackStats get() = playback.stats

    override var seekMode: SeekMode
        get() = playback.seekMode
        set(value) {
            playback.seekMode = value
        }

    override var onPlaybackEnded: (() -> Unit)?
        get() = playback.onPlaybackEnded
        set(value) {
            playback.onPlaybackEnded = value
        }

    override var onRestart: (() -> Unit)?
        get() = playback.onRestart
        set(value) {
            playback.onRestart = value
        }

    final override val playlist: List<MediaItem> get() = playback.playlist
    final override val currentIndex: Int get() = playback.currentIndex

    override var repeatMode: RepeatMode
        get() = playback.repeatMode
        set(value) {
            playback.repeatMode = value
        }

    override var shuffle: Boolean
        get() = playback.shuffle
        set(value) {
            playback.shuffle = value
        }

    override var onItemChanged: ((Int) -> Unit)?
        get() = playback.onItemChanged
        set(value) {
            playback.onItemChanged = value
        }

    override fun setPlaylist(
        items: List<MediaItem>,
        startIndex: Int,
        initializeplayerState: InitialPlayerState,
    ): Unit = playback.setPlaylist(items, startIndex, initializeplayerState)

    override fun next(): Unit = playback.next()

    override fun previous(): Unit = playback.previous()

    override fun skipTo(index: Int): Unit = playback.skipTo(index)

    final override val isLive: Boolean get() = playback.isLive
    final override val seekableStartMs: Long get() = playback.seekableStartMs
    final override val seekableEndMs: Long get() = playback.seekableEndMs

    final override val tracks: List<MediaTrack> get() = playback.tracks
    final override val cues: List<String> get() = playback.cues
    final override val subtitleCues: List<SubtitleCue> get() = playback.subtitleCues

    override fun selectTrack(track: MediaTrack): Unit = playback.selectTrack(track)

    override fun clearTrackSelection(type: TrackType): Unit = playback.clearTrackSelection(type)

    override var isFullscreen: Boolean by mutableStateOf(false)

    override fun toggleFullscreen() {
        isFullscreen = !isFullscreen
    }

    // ---- Subtitles: pure state, rendered by the common subtitle layer ----
    override var subtitlesEnabled: Boolean by mutableStateOf(false)
    override var currentSubtitleTrack: SubtitleTrack? by mutableStateOf(null)
    override val availableSubtitleTracks: MutableList<SubtitleTrack> = mutableListOf()
    override var subtitleTextStyle: TextStyle by mutableStateOf(
        TextStyle(color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Normal),
    )
    override var subtitleBackgroundColor: Color by mutableStateOf(Color.Black.copy(alpha = 0.5f))

    override fun selectSubtitleTrack(track: SubtitleTrack?) {
        currentSubtitleTrack = track
        subtitlesEnabled = track != null
    }

    override fun disableSubtitles() {
        subtitlesEnabled = false
        currentSubtitleTrack = null
    }

    // ---- Playback ----
    override fun openUri(
        uri: String,
        initializeplayerState: InitialPlayerState,
    ): Unit = playback.openUri(uri, initializeplayerState)

    override fun openFile(
        file: PlatformFile,
        initializeplayerState: InitialPlayerState,
    ): Unit = playback.openFile(file, initializeplayerState)

    override fun openAsset(
        fileName: String,
        initializeplayerState: InitialPlayerState,
    ): Unit = playback.openAsset(fileName, initializeplayerState)

    override fun play(): Unit = playback.play()

    override fun pause(): Unit = playback.pause()

    override fun stop(): Unit = playback.stop()

    override fun seekTo(value: Float): Unit = playback.seekTo(value)

    override fun clearError(): Unit = playback.clearError()

    override fun clearCache(): Unit = playback.clearCache()

    override fun dispose(): Unit = playback.dispose()
}
