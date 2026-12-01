package dev.nucleusframework.mediaplayer.util

import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi

/** Severity of the media player's internal log messages. */
public enum class MediaPlayerLoggingLevel {
    VERBOSE,
    DEBUG,
    INFO,
    WARN,
    ERROR,
}

/**
 * Enables the media player's internal logging on Android, iOS and the web.
 *
 * On the desktop every message goes to `java.util.logging` under the
 * `dev.nucleusframework.mediaplayer` logger, whose level the application controls:
 * this switch is ignored there.
 */
public var allowMediaPlayerLogging: Boolean = false

/** Minimum severity printed when [allowMediaPlayerLogging] is on (ignored on the desktop). */
public var mediaPlayerLoggingLevel: MediaPlayerLoggingLevel = MediaPlayerLoggingLevel.VERBOSE

/** Writes one message to the platform's log. */
internal expect fun platformLog(
    level: MediaPlayerLoggingLevel,
    tag: String,
    message: () -> String,
)

/** Prints a message when the switch and the level allow it (non-desktop targets). */
internal inline fun printLog(
    level: MediaPlayerLoggingLevel,
    tag: String,
    message: () -> String,
) {
    if (allowMediaPlayerLogging && level >= mediaPlayerLoggingLevel) {
        println("${level.name.first()}: [$tag] ${message()}")
    }
}

/** The media modules' logger for one [tag]; shared by `media-player` and `audio-player`. */
@InternalMediaPlayerApi
public class TaggedLogger(
    private val tag: String,
) {
    /** Logs at [MediaPlayerLoggingLevel.VERBOSE]. */
    public fun v(message: () -> String): Unit = platformLog(MediaPlayerLoggingLevel.VERBOSE, tag, message)

    /** Logs at [MediaPlayerLoggingLevel.DEBUG]. */
    public fun d(message: () -> String): Unit = platformLog(MediaPlayerLoggingLevel.DEBUG, tag, message)

    /** Logs at [MediaPlayerLoggingLevel.INFO]. */
    public fun i(message: () -> String): Unit = platformLog(MediaPlayerLoggingLevel.INFO, tag, message)

    /** Logs at [MediaPlayerLoggingLevel.WARN]. */
    public fun w(message: () -> String): Unit = platformLog(MediaPlayerLoggingLevel.WARN, tag, message)

    /** Logs at [MediaPlayerLoggingLevel.ERROR]. */
    public fun e(message: () -> String): Unit = platformLog(MediaPlayerLoggingLevel.ERROR, tag, message)
}
