package dev.nucleusframework.mediaplayer

/**
 * Marks API meant for Nucleus's own modules (`media-player`, `audio-player`) and test tooling
 * (the conformance runners), with no stability guarantee.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.PROPERTY, AnnotationTarget.FUNCTION, AnnotationTarget.CONSTRUCTOR)
public annotation class InternalMediaPlayerApi

/** One entry of [MediaPlaybackState.traceObserver]. */
@InternalMediaPlayerApi
public sealed interface PlayerTrace {
    /** The discrete state after a change. */
    public data class State(
        val hasMedia: Boolean,
        val isLoading: Boolean,
        val isPlaying: Boolean,
        val error: VideoPlayerError?,
    ) : PlayerTrace

    /** The end of the media was reached without looping ([MediaPlaybackState.onPlaybackEnded]). */
    public data object Ended : PlayerTrace

    /** A loop restarted the media ([MediaPlaybackState.onRestart]). */
    public data object Restarted : PlayerTrace

    /** The playlist moved on to item [index] at the end of the previous one. */
    public data class ItemChanged(
        val index: Int,
    ) : PlayerTrace
}
