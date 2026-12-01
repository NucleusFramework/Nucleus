package dev.nucleusframework.mediaplayer.util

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

internal class TaggedLogger(
    private val tag: String,
) {
    fun v(message: () -> String) = platformLog(MediaPlayerLoggingLevel.VERBOSE, tag, message)

    fun d(message: () -> String) = platformLog(MediaPlayerLoggingLevel.DEBUG, tag, message)

    fun i(message: () -> String) = platformLog(MediaPlayerLoggingLevel.INFO, tag, message)

    fun w(message: () -> String) = platformLog(MediaPlayerLoggingLevel.WARN, tag, message)

    fun e(message: () -> String) = platformLog(MediaPlayerLoggingLevel.ERROR, tag, message)
}
