package dev.nucleusframework.player.core.engine

import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.createVideoPlayerState
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/**
 * The one player of the app, shared by every feature through their gateways: the stage shows its
 * picture, the transport bar drives it, the playlist feeds it, the tools tune it.
 *
 * Created on first use, from the composition: the media engine posts to the main dispatcher,
 * which exists once `nucleusApplication` runs.
 */
@SingleIn(AppScope::class)
@Inject
class PlayerEngine {
    private val created = lazy { createVideoPlayerState() }
    val player: VideoPlayerState by created

    /** Stops and frees the player (its pipeline, its sound) if it was ever created. Idempotent. */
    fun release() {
        if (created.isInitialized()) player.dispose()
    }
}
