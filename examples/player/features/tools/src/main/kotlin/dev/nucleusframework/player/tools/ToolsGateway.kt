package dev.nucleusframework.player.tools

import androidx.compose.runtime.snapshotFlow
import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.PlaybackStats
import dev.nucleusframework.mediaplayer.SubtitleTrack
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.player.core.engine.PlayerEngine
import dev.nucleusframework.player.core.storage.PlayerSettings
import dev.nucleusframework.player.core.storage.SettingsStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.openFilePicker
import io.github.vinceglb.filekit.path
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged

/** What the media plays and is, read from the engine. */
data class MediaFacts(
    val uri: String? = null,
    val title: String? = null,
    val durationMs: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val frameRate: Float? = null,
    val bitrate: Long? = null,
    val mimeType: String? = null,
    val audioChannels: Int? = null,
    val audioSampleRate: Int? = null,
    val tracks: List<MediaTrack> = emptyList(),
    val subtitle: SubtitleTrack? = null,
    val externalSubtitles: List<SubtitleTrack> = emptyList(),
    val hasMedia: Boolean = false,
)

/** What the tools need: the player's audio processing, its tracks and facts, a file dialog. */
interface ToolsGateway {
    fun facts(): Flow<MediaFacts>

    fun stats(): PlaybackStats

    fun setEffects(
        loudnessDb: Float,
        bands: List<EqualizerBand>,
    )

    fun setPreservesPitch(preserves: Boolean)

    val preservesPitch: Boolean

    fun selectTrack(track: MediaTrack)

    fun clearTrack(type: TrackType)

    fun showSubtitles(track: SubtitleTrack?)

    suspend fun pickSubtitleFile(): String?

    val saved: PlayerSettings

    fun save(change: (PlayerSettings) -> PlayerSettings)
}

@ContributesBinding(AppScope::class)
@Inject
class PlayerToolsGateway(
    private val engine: PlayerEngine,
    private val settings: SettingsStore,
) : ToolsGateway {
    override fun facts(): Flow<MediaFacts> =
        snapshotFlow {
            val p = engine.player
            val m = p.metadata
            MediaFacts(
                uri = p.playlist.getOrNull(p.currentIndex)?.uri,
                title = p.playlist.getOrNull(p.currentIndex)?.title ?: m.title,
                durationMs = m.duration,
                width = m.width,
                height = m.height,
                frameRate = m.frameRate,
                bitrate = m.bitrate,
                mimeType = m.mimeType,
                audioChannels = m.audioChannels,
                audioSampleRate = m.audioSampleRate,
                tracks = p.tracks,
                subtitle = p.currentSubtitleTrack.takeIf { p.subtitlesEnabled },
                externalSubtitles = p.availableSubtitleTracks.toList(),
                hasMedia = p.hasMedia,
            )
        }.distinctUntilChanged()

    override fun stats(): PlaybackStats = engine.player.stats

    override fun setEffects(
        loudnessDb: Float,
        bands: List<EqualizerBand>,
    ) {
        engine.player.playback.loudnessGainDb = loudnessDb
        engine.player.playback.equalizer = bands
    }

    override fun setPreservesPitch(preserves: Boolean) {
        engine.player.playback.preservesPitch = preserves
    }

    override val preservesPitch: Boolean get() = engine.player.playback.preservesPitch

    override fun selectTrack(track: MediaTrack) = engine.player.selectTrack(track)

    override fun clearTrack(type: TrackType) = engine.player.clearTrackSelection(type)

    override fun showSubtitles(track: SubtitleTrack?) {
        val p = engine.player
        if (track == null) {
            p.disableSubtitles()
        } else {
            if (track !in p.availableSubtitleTracks) p.availableSubtitleTracks += track
            p.selectSubtitleTrack(track)
        }
    }

    override suspend fun pickSubtitleFile(): String? =
        FileKit.openFilePicker(type = FileKitType.File(listOf("srt", "vtt")))?.path

    override val saved: PlayerSettings get() = settings.current

    override fun save(change: (PlayerSettings) -> PlayerSettings) = settings.update(change)
}
