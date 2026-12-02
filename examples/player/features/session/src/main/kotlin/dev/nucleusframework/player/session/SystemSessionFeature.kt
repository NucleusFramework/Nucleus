package dev.nucleusframework.player.session

import androidx.compose.runtime.Composable
import dev.nucleusframework.mediaplayer.MediaPlaybackState
import dev.nucleusframework.mediaplayer.session.MediaSessionEffect
import dev.nucleusframework.player.core.engine.PlayerEngine
import dev.nucleusframework.player.core.feature.Feature
import dev.nucleusframework.player.core.feature.FeatureDescriptor
import dev.nucleusframework.player.core.feature.FeatureId
import dev.nucleusframework.player.core.feature.Slot
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject

/** What the session needs: the player's playback state. */
interface SessionGateway {
    val playback: MediaPlaybackState
}

@ContributesBinding(AppScope::class)
@Inject
class PlayerSessionGateway(
    private val engine: PlayerEngine,
) : SessionGateway {
    override val playback: MediaPlaybackState get() = engine.player.playback
}

/**
 * The system's media controls (MPRIS on Linux, SMTC on Windows, Now Playing on macOS): the item
 * playing, its position and whether it plays go there, and their commands (the keyboard's media
 * keys, the desktop's applet) come back to the player.
 */
@ContributesIntoSet(AppScope::class)
@Inject
class SystemSessionFeature(
    private val gateway: SessionGateway,
) : Feature {
    override val descriptor = FeatureDescriptor(ID, "System media controls", Slot.Background)

    @Composable
    override fun Content() {
        MediaSessionEffect(gateway.playback)
    }

    companion object {
        val ID = FeatureId("session.system")
    }
}
