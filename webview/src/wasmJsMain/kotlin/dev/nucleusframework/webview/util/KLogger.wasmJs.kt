package dev.nucleusframework.webview.util

internal actual val defaultMinSeverity: KLogSeverity = KLogSeverity.None

internal actual fun platformLog(
    severity: KLogSeverity,
    tag: String?,
    t: Throwable?,
    msg: () -> String,
) {
    val prefix = if (tag.isNullOrBlank()) "[WebView] " else "[WebView][$tag] "
    println(prefix + msg())
    if (t != null) println(t.toString())
}
