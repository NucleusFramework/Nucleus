package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.ios.IosPlaybackEngine
import dev.nucleusframework.mediaplayer.util.PipResult
import platform.AVKit.AVPictureInPictureController

/** Creates the iOS player, backed by AVPlayer. */
public actual fun createVideoPlayerState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
): VideoPlayerState = IosVideoPlayerState(IosPlaybackEngine(audioMode, cacheConfig))

/**
 * The iOS player: [DefaultVideoPlayerState] plus picture-in-picture, driven through the
 * `AVPlayerLayer` its `VideoPlayerSurface` creates.
 */
@Stable
public class IosVideoPlayerState internal constructor(
    engine: PlaybackEngine,
) : DefaultVideoPlayerState(engine) {
    internal var pipController: AVPictureInPictureController? = null

    override val isPipSupported: Boolean
        get() = AVPictureInPictureController.isPictureInPictureSupported()

    private var pipEnabled by mutableStateOf(false)
    override var isPipEnabled: Boolean
        get() = pipEnabled
        set(value) {
            pipController?.setCanStartPictureInPictureAutomaticallyFromInline(value)
            pipEnabled = value
        }

    override var isPipActive: Boolean by mutableStateOf(false)

    override suspend fun enterPip(): PipResult {
        if (!isPipSupported) return PipResult.NotSupported
        if (!isPipEnabled) return PipResult.NotEnabled
        val controller = pipController ?: return PipResult.NotPossible
        controller.setCanStartPictureInPictureAutomaticallyFromInline(true)
        controller.startPictureInPicture()
        isPipActive = true
        return PipResult.Success
    }
}
