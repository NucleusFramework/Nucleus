package dev.nucleusframework.mediaplayer.session

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.core.net.toUri
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.kdroid.androidcontextprovider.ContextProvider
import androidx.media3.common.MediaItem as Media3Item

/**
 * Android: a Media3 `MediaSession` (the notification, the lock screen, headsets, Android Auto)
 * over an adapter player showing the common state. Declare [NucleusPlaybackService] in the app's
 * manifest (`foregroundServiceType="mediaPlayback"`) for the notification and for playback to go
 * on in the background.
 */
public actual fun platformMediaSession(): PlatformMediaSession = AndroidMediaSession(ContextProvider.getContext())

@UnstableApi
internal class AndroidMediaSession(
    context: Context,
) : PlatformMediaSession {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var player: SessionPlayer? = null
    private var session: MediaSession? = null

    override fun start(onCommand: (SessionCommand) -> Unit) {
        main.post {
            val p = SessionPlayer(onCommand)
            player = p
            session =
                MediaSession
                    .Builder(context, p)
                    .setId(SESSION_ID)
                    .build()
                    .also { current = it }
            startServiceIfDeclared()
        }
    }

    override fun update(state: SessionState) {
        main.post { player?.show(state) }
    }

    override fun release() {
        main.post {
            session?.let { if (current === it) current = null }
            session?.release()
            session = null
            player?.release()
            player = null
        }
    }

    private fun startServiceIfDeclared() {
        val component = ComponentName(context, NucleusPlaybackService::class.java)
        val declared =
            runCatching { context.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA) }.isSuccess
        if (declared) runCatching { context.startService(Intent(context, NucleusPlaybackService::class.java)) }
    }

    companion object {
        private const val SESSION_ID = "nucleus-media-session"

        /** The session the service publishes (the latest binding's). */
        @Volatile
        internal var current: MediaSession? = null
    }
}

/**
 * The player Media3 sees: the common [SessionState] as a three-item playlist at most (previous,
 * current, next: the controls show next / previous only when there is one) and its commands
 * turned into [SessionCommand]s.
 */
@UnstableApi
private class SessionPlayer(
    private val onCommand: (SessionCommand) -> Unit,
) : SimpleBasePlayer(Looper.getMainLooper()) {
    private var shown: SessionState? = null

    fun show(state: SessionState) {
        shown = state
        invalidateState()
    }

    private val currentIndex: Int get() = if (shown?.hasPrevious == true) 1 else 0

    override fun getState(): State {
        val s = shown
        val builder =
            State
                .Builder()
                .setAvailableCommands(
                    Player.Commands
                        .Builder()
                        .addAll(
                            COMMAND_PLAY_PAUSE,
                            COMMAND_STOP,
                            COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                            COMMAND_SEEK_TO_NEXT,
                            COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                            COMMAND_SEEK_TO_PREVIOUS,
                            COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                            COMMAND_GET_CURRENT_MEDIA_ITEM,
                            COMMAND_GET_METADATA,
                            COMMAND_GET_TIMELINE,
                        ).build(),
                )
        if (s == null) return builder.setPlaybackState(STATE_IDLE).build()
        val items = mutableListOf<MediaItemData>()
        if (s.hasPrevious) items += placeholder("previous")
        items +=
            MediaItemData
                .Builder("current")
                .setMediaItem(Media3Item.Builder().setMediaId("current").build())
                .setMediaMetadata(
                    MediaMetadata
                        .Builder()
                        .setTitle(s.title)
                        .setArtist(s.artist)
                        .apply { s.artworkUri?.let { setArtworkUri(it.toUri()) } }
                        .build(),
                ).setDurationUs(if (s.durationMs > 0) s.durationMs * US_PER_MS else androidx.media3.common.C.TIME_UNSET)
                .setIsSeekable(s.durationMs > 0)
                .build()
        if (s.hasNext) items += placeholder("next")
        return builder
            .setPlaylist(items)
            .setCurrentMediaItemIndex(currentIndex)
            .setPlaybackState(STATE_READY)
            .setPlayWhenReady(s.playing, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setContentPositionMs(s.positionMs)
            .build()
    }

    private fun placeholder(id: String): MediaItemData =
        MediaItemData.Builder(id).setMediaItem(Media3Item.Builder().setMediaId(id).build()).build()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        onCommand(if (playWhenReady) SessionCommand.Play else SessionCommand.Pause)
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        onCommand(SessionCommand.Stop)
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        when {
            mediaItemIndex > currentIndex -> onCommand(SessionCommand.Next)
            mediaItemIndex < currentIndex -> onCommand(SessionCommand.Previous)
            seekCommand == COMMAND_SEEK_TO_PREVIOUS -> onCommand(SessionCommand.Previous)
            else -> onCommand(SessionCommand.SeekTo(positionMs.coerceAtLeast(0)))
        }
        return Futures.immediateVoidFuture()
    }

    private companion object {
        const val US_PER_MS = 1_000L
    }
}

/**
 * Publishes the player's session to the system: the media notification, and playback going on in
 * the background. Declare it in the app's manifest:
 * ```xml
 * <service android:name="dev.nucleusframework.mediaplayer.session.NucleusPlaybackService"
 *     android:foregroundServiceType="mediaPlayback" android:exported="true">
 *     <intent-filter><action android:name="androidx.media3.session.MediaSessionService" /></intent-filter>
 * </service>
 * ```
 * with the `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_MEDIA_PLAYBACK` permissions.
 */
@UnstableApi
public open class NucleusPlaybackService : MediaSessionService() {
    override fun onCreate() {
        super.onCreate()
        AndroidMediaSession.current?.let(::addSession)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = AndroidMediaSession.current
}
