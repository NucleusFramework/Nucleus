package dev.nucleusframework.webview.setting

import androidx.compose.ui.graphics.Color

/**
 * Platform-specific settings containers.
 */
public sealed class PlatformWebSettings {
    /** `android.webkit.WebSettings` options, ignored on other platforms. */
    public data class AndroidWebSettings(
        var allowFileAccess: Boolean = false,
        var textZoom: Int = 100,
        var useWideViewPort: Boolean = false,
        var domStorageEnabled: Boolean = false,
    ) : PlatformWebSettings() {
        /**
         * `WebSettings.mediaPlaybackRequiresUserGesture`: when true (Android's default), media
         * started by a script without a user gesture does not play. Read when the WebView is created.
         */
        public var mediaPlaybackRequiresUserGesture: Boolean = true
    }

    /** Options of the desktop engines (WebView2, WKWebView, WebKitGTK), ignored on other platforms. */
    public data class DesktopWebSettings(
        /**
         * When false (default), the page paints on an opaque white surface like a
         * normal browser. When true, the WebView chrome is fully transparent so
         * Compose content underneath can show through.
         */
        var transparent: Boolean = false,
        var dataDirectory: String? = null,
        var initScript: String? = null,
        var enableClipboard: Boolean = true,
        var enableDevtools: Boolean = false,
        var enableNavigationGestures: Boolean = true,
        var incognito: Boolean = false,
        var autoplayWithoutUserInteraction: Boolean = false,
        var focused: Boolean = true,
    ) : PlatformWebSettings()

    /** `WKWebView` options on iOS, ignored on other platforms. */
    public data class IOSWebSettings(
        var opaque: Boolean = false,
        var backgroundColor: Color? = null,
        var isInspectable: Boolean = false,
    ) : PlatformWebSettings() {
        /**
         * `WKWebViewConfiguration.allowsInlineMediaPlayback`: when false (the iPhone's default), a
         * video goes fullscreen as soon as it plays. Read when the WebView is created.
         */
        public var allowsInlineMediaPlayback: Boolean = false

        /**
         * When true (WebKit's default), media started by a script without a user gesture does not
         * play (`mediaTypesRequiringUserActionForPlayback`). Read when the WebView is created.
         */
        public var mediaPlaybackRequiresUserAction: Boolean = true
    }

    /** Options of the `iframe` hosting the page on wasmJs, ignored on other platforms. */
    public data class WasmJSWebSettings(
        var backgroundColor: Color? = null,
        var showBorder: Boolean = false,
        var enableSandbox: Boolean = false,
        var customContainerStyle: String? = null,
        var allowFullscreen: Boolean = true,
        var borderStyle: String = "1px solid #ccc",
        var sandboxPermissions: String = "allow-scripts allow-same-origin allow-forms",
    ) : PlatformWebSettings()
}
