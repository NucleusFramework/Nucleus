package dev.nucleusframework.mediaplayer.util

import java.util.logging.Level
import java.util.logging.Logger

private val logger: Logger = Logger.getLogger("dev.nucleusframework.mediaplayer")

// Everything reaches java.util.logging, which applies the app's own levels.
internal actual fun platformLog(
    level: MediaPlayerLoggingLevel,
    tag: String,
    message: () -> String,
) {
    val julLevel =
        when (level) {
            MediaPlayerLoggingLevel.VERBOSE -> Level.FINEST
            MediaPlayerLoggingLevel.DEBUG -> Level.FINE
            MediaPlayerLoggingLevel.INFO -> Level.INFO
            MediaPlayerLoggingLevel.WARN -> Level.WARNING
            MediaPlayerLoggingLevel.ERROR -> Level.SEVERE
        }
    if (logger.isLoggable(julLevel)) logger.log(julLevel, "[$tag] ${message()}")
}
