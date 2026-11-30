package dev.nucleusframework.webview.web

import androidx.compose.runtime.Immutable

/** A load error reported by the WebView; [code] is the platform engine's own error code. */
@Immutable
public data class WebViewError(
    val code: Int,
    val description: String,
    val isFromMainFrame: Boolean,
)
