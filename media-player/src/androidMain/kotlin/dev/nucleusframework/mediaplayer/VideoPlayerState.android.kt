package dev.nucleusframework.mediaplayer

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.os.Build
import android.util.Rational
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import com.kdroid.androidcontextprovider.ContextProvider
import dev.nucleusframework.mediaplayer.util.PipResult
import java.lang.ref.WeakReference

/** Creates the Android player, backed by Media3 ExoPlayer. */
public actual fun createVideoPlayerState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
): VideoPlayerState = AndroidVideoPlayerState(createMediaPlaybackState(audioMode, cacheConfig))

/**
 * The Android player: [DefaultVideoPlayerState] plus picture-in-picture, which needs the host
 * activity ([activity], set by the app) and its `onPictureInPictureModeChanged` callback.
 */
@Stable
public class AndroidVideoPlayerState internal constructor(
    playback: MediaPlaybackState,
) : DefaultVideoPlayerState(playback) {
    /** Whether the surface fills the screen for picture-in-picture. */
    public var isPipFullScreen: Boolean by mutableStateOf(false)
        private set

    override val isPipSupported: Boolean
        get() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
            val ctx = activity.get() ?: runCatching { ContextProvider.getContext() }.getOrNull() ?: return false
            return ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        }

    override var isPipEnabled: Boolean by mutableStateOf(false)
    override var isPipActive: Boolean by mutableStateOf(false)

    init {
        current = WeakReference(this)
    }

    /** Switches the picture-in-picture window between fit and fill. */
    public fun togglePipFullScreen() {
        isPipFullScreen = !isPipFullScreen
    }

    override suspend fun enterPip(): PipResult {
        if (!isPipSupported) return PipResult.NotSupported
        if (!isPipEnabled) return PipResult.NotEnabled
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return PipResult.NotPossible
        val host = activity.get() ?: return PipResult.NotPossible
        if (!isPipFullScreen) {
            togglePipFullScreen()
            // Two frames: the fullscreen layout must be on screen before the system snapshots it.
            withFrameNanos { }
            withFrameNanos { }
        }
        val ratio =
            if (aspectRatio >
                0f
            ) {
                Rational((aspectRatio * RATIONAL_SCALE).toInt(), RATIONAL_SCALE)
            } else {
                Rational(DEFAULT_RATIO_W, DEFAULT_RATIO_H)
            }
        val params =
            PictureInPictureParams
                .Builder()
                .setAspectRatio(ratio)
                .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAutoEnterEnabled(true) }
                .build()
        return if (host.enterPictureInPictureMode(params)) {
            isPipActive = true
            PipResult.Success
        } else {
            PipResult.NotPossible
        }
    }

    /** Picture-in-picture hooks the host activity wires up. */
    public companion object {
        /** Activity hosting the player, used for picture-in-picture. */
        public var activity: WeakReference<Activity> = WeakReference(null)

        private var current: WeakReference<AndroidVideoPlayerState>? = null

        /** Call this from `Activity.onPictureInPictureModeChanged()`. */
        public fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
            current?.get()?.isPipActive = isInPictureInPictureMode
        }

        private const val RATIONAL_SCALE = 1000
        private const val DEFAULT_RATIO_W = 16
        private const val DEFAULT_RATIO_H = 9
    }
}
