package dev.nucleusframework.webview.web

/** Loading progress of the current page. */
public sealed class LoadingState {
    /** No load has started yet. */
    public data object Initializing : LoadingState()

    /** A page is loading; [progress] goes from 0 to 1. */
    public data class Loading(
        val progress: Float,
    ) : LoadingState()

    /** The last load ended, successfully or not. */
    public data object Finished : LoadingState()
}
