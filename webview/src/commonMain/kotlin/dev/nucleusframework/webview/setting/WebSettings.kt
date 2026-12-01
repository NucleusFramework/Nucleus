package dev.nucleusframework.webview.setting

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import dev.nucleusframework.webview.util.KLogSeverity
import dev.nucleusframework.webview.util.KLogger

/**
 * Web settings for different platforms.
 *
 * Each platform applies the subset it supports.
 */
@Stable
public class WebSettings {
    public var isJavaScriptEnabled: Boolean by mutableStateOf(true)

    public var customUserAgentString: String? by mutableStateOf(null)

    public var zoomLevel: Double by mutableStateOf(1.0)

    public var supportZoom: Boolean by mutableStateOf(true)

    public var allowFileAccessFromFileURLs: Boolean by mutableStateOf(false)

    public var allowUniversalAccessFromFileURLs: Boolean by mutableStateOf(false)

    private var logSeverityState: KLogSeverity by mutableStateOf(KLogSeverity.None)

    public var logSeverity: KLogSeverity
        get() = logSeverityState
        set(value) {
            logSeverityState = value
            KLogger.setMinSeverity(value)
        }

    public var backgroundColor: Color by mutableStateOf(Color.Transparent)

    public val androidWebSettings: PlatformWebSettings.AndroidWebSettings = PlatformWebSettings.AndroidWebSettings()

    public val desktopWebSettings: PlatformWebSettings.DesktopWebSettings = PlatformWebSettings.DesktopWebSettings()

    public val iOSWebSettings: PlatformWebSettings.IOSWebSettings = PlatformWebSettings.IOSWebSettings()

    public val wasmJSWebSettings: PlatformWebSettings.WasmJSWebSettings = PlatformWebSettings.WasmJSWebSettings()
}
