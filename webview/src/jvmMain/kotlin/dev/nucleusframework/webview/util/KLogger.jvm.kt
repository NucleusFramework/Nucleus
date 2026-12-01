package dev.nucleusframework.webview.util

import java.util.logging.Level
import java.util.logging.Logger

private val logger: Logger = Logger.getLogger("dev.nucleusframework.webview")

// Everything reaches java.util.logging, which applies the app's own levels.
internal actual val defaultMinSeverity: KLogSeverity = KLogSeverity.Verbose

internal actual fun platformLog(
    severity: KLogSeverity,
    tag: String?,
    t: Throwable?,
    msg: () -> String,
) {
    val level =
        when (severity) {
            KLogSeverity.Verbose -> Level.FINEST
            KLogSeverity.Debug -> Level.FINE
            KLogSeverity.Info -> Level.INFO
            KLogSeverity.Warn -> Level.WARNING
            KLogSeverity.Error, KLogSeverity.Assert -> Level.SEVERE
            KLogSeverity.None -> return
        }
    if (!logger.isLoggable(level)) return
    val text = if (tag.isNullOrBlank()) msg() else "[$tag] ${msg()}"
    logger.log(level, text, t)
}
