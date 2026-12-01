package dev.nucleusframework.mediaplayer

/**
 * Marks API meant for Nucleus's own test tooling (the conformance runners), with no stability
 * guarantee.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.PROPERTY, AnnotationTarget.FUNCTION)
public annotation class InternalMediaPlayerApi

/** One entry of [DefaultVideoPlayerState.traceObserver]. */
@InternalMediaPlayerApi
public sealed interface PlayerTrace {
    /** The discrete state after a change. */
    public data class State(
        val hasMedia: Boolean,
        val isLoading: Boolean,
        val isPlaying: Boolean,
        val error: VideoPlayerError?,
    ) : PlayerTrace

    /** The end of the media was reached without looping ([VideoPlayerState.onPlaybackEnded]). */
    public data object Ended : PlayerTrace

    /** A loop restarted the media ([VideoPlayerState.onRestart]). */
    public data object Restarted : PlayerTrace
}
