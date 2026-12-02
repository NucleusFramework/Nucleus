package dev.nucleusframework.mediaplayer.util

/** Outcome of [dev.nucleusframework.mediaplayer.VideoPlayerState.enterPip]. */
public sealed interface PipResult {
    /** The player entered picture-in-picture. */
    public data object Success : PipResult

    /** The platform has no picture-in-picture. */
    public data object NotSupported : PipResult

    /** Picture-in-picture is supported but not enabled on this player. */
    public data object NotEnabled : PipResult

    /** Supported and enabled, but the current conditions do not allow it. */
    public data object NotPossible : PipResult
}
