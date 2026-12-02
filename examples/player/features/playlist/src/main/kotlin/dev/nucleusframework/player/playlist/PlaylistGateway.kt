package dev.nucleusframework.player.playlist

import androidx.compose.runtime.snapshotFlow
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.RepeatMode
import dev.nucleusframework.player.core.engine.PlayerEngine
import dev.nucleusframework.player.core.shell.ShellCommands
import dev.nucleusframework.player.core.shell.ShellRequest
import dev.nucleusframework.player.core.storage.PlayerSettings
import dev.nucleusframework.player.core.storage.SettingsStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.openFilePicker
import io.github.vinceglb.filekit.path
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Media the native file dialog offers. */
val MEDIA_EXTENSIONS: List<String> =
    listOf(
        "mp4",
        "m4v",
        "mkv",
        "webm",
        "mov",
        "avi",
        "wmv",
        "ts",
        "mpg",
        "mpeg",
        "ogv",
        "mp3",
        "m4a",
        "aac",
        "flac",
        "wav",
        "ogg",
        "opus",
        "wma",
        "m3u8",
        "mpd",
    )

/** What the playlist needs from the outside: the file dialog, the player, the settings, the shell. */
interface PlaylistGateway {
    suspend fun pickMedia(): List<String>

    /** Gives [items] to the player and opens [index], playing or paused. */
    fun load(
        items: List<PlaylistEntry>,
        index: Int,
        play: Boolean,
    )

    /**
     * Gives the edited [items] to the player while it keeps [current] (its new index): reopened
     * where it was, playing if it played.
     */
    fun replaceKeepingCurrent(
        items: List<PlaylistEntry>,
        current: Int,
    )

    fun stop()

    /** The index of the item the player has. */
    fun currentIndex(): Flow<Int>

    fun setModes(
        repeat: RepeatMode,
        shuffle: Boolean,
    )

    val saved: PlayerSettings

    fun save(change: (PlayerSettings) -> PlayerSettings)

    fun showOpenUrl()

    fun hideOpenUrl()
}

@ContributesBinding(AppScope::class)
@Inject
class PlayerPlaylistGateway(
    private val engine: PlayerEngine,
    private val settings: SettingsStore,
    private val shell: ShellCommands,
) : PlaylistGateway {
    override suspend fun pickMedia(): List<String> =
        FileKit
            .openFilePicker(type = FileKitType.File(MEDIA_EXTENSIONS), mode = FileKitMode.Multiple())
            ?.map { it.path }
            .orEmpty()

    override fun load(
        items: List<PlaylistEntry>,
        index: Int,
        play: Boolean,
    ) {
        engine.player.setPlaylist(
            items.map { MediaItem(it.uri, title = it.title) },
            index,
            if (play) InitialPlayerState.PLAY else InitialPlayerState.PAUSE,
        )
    }

    override fun replaceKeepingCurrent(
        items: List<PlaylistEntry>,
        current: Int,
    ) {
        val p = engine.player
        val playing = p.isPlaying
        val positionMs = (p.currentTime * 1000).toLong()
        load(items, current, playing)
        if (positionMs > 0) p.playback.seekToMillis(positionMs)
    }

    override fun stop() {
        engine.player.stop()
        engine.player.setPlaylist(emptyList())
    }

    override fun currentIndex(): Flow<Int> = snapshotFlow { engine.player.currentIndex }.distinctUntilChanged()

    override fun setModes(
        repeat: RepeatMode,
        shuffle: Boolean,
    ) {
        engine.player.repeatMode = repeat
        engine.player.shuffle = shuffle
    }

    override val saved: PlayerSettings get() = settings.current

    override fun save(change: (PlayerSettings) -> PlayerSettings) = settings.update(change)

    override fun showOpenUrl() = shell.send(ShellRequest.OpenTool(OpenUrlFeature.ID))

    override fun hideOpenUrl() = shell.send(ShellRequest.CloseTool(OpenUrlFeature.ID))
}
