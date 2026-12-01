package dev.nucleusframework.mediaplayer.util

internal actual fun platformLog(
    level: MediaPlayerLoggingLevel,
    tag: String,
    message: () -> String,
): Unit = printLog(level, tag, message)
