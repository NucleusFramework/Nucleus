package dev.nucleusframework.mediaplayer

import androidx.media3.common.util.UnstableApi
import com.kdroid.androidcontextprovider.ContextProvider
import dev.nucleusframework.mediaplayer.android.AndroidPlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener

/** Android: Media3 ExoPlayer. */
@androidx.annotation.OptIn(UnstableApi::class)
public actual fun createMediaPlaybackState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
    audioOnly: Boolean,
): MediaPlaybackState {
    // No context in previews or before ContextProvider ran: a player whose opens fail clearly.
    val context = runCatching { ContextProvider.getContext() }.getOrNull() ?: return MediaPlaybackState(NoContextEngine)
    return MediaPlaybackState(AndroidPlaybackEngine(context.applicationContext, audioMode, cacheConfig, audioOnly))
}

private object NoContextEngine : PlaybackEngine {
    override fun open(
        uri: String,
        listener: SessionListener,
        headers: Map<String, String>,
    ): PlaybackSession {
        listener.onError(
            SessionErrorKind.Unknown,
            "Android context is not available (preview or missing ContextProvider)",
        )
        return object : PlaybackSession {
            override fun play() = Unit

            override fun pause() = Unit

            override fun seekTo(positionMs: Long) = Unit

            override fun setVolume(volume: Float) = Unit

            override fun setRate(rate: Float) = Unit

            override val positionMs: Long get() = 0L

            override fun release() = Unit
        }
    }
}
