package dev.nucleusframework.mediaplayer

/**
 * Represents different types of errors that can occur during video playback in a video player.
 *
 * This sealed class is used for error reporting and handling within the video player system.
 * Each type of error is represented as a subclass of `VideoPlayerError` with an associated descriptive message.
 *
 * Subclasses:
 * - `CodecError`: Indicates an issue with the codec, such as unsupported formats.
 * - `NetworkError`: Represents network-related problems, like connectivity issues.
 * - `SourceError`: Relates to issues with the video source, such as an invalid or unavailable file/URL.
 * - `UnknownError`: Covers any issues that do not fit into the other categories.
 */
public sealed class VideoPlayerError {
    /** The codec or format of the media is not supported. */
    public data class CodecError(
        val message: String,
    ) : VideoPlayerError()

    /** The media could not be fetched over the network. */
    public data class NetworkError(
        val message: String,
    ) : VideoPlayerError()

    /** The source is invalid, missing or unreadable. */
    public data class SourceError(
        val message: String,
    ) : VideoPlayerError()

    /** Any other playback failure. */
    public data class UnknownError(
        val message: String,
    ) : VideoPlayerError()
}
