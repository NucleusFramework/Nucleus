package dev.nucleusframework.webview.cookie

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Formats [expiresDate] as the GMT date of a cookie's `Expires` attribute. */
public actual fun getCookieExpirationDate(expiresDate: Long): String {
    val sdf =
        SimpleDateFormat(
            // pattern =
            "EEE, dd MMM yyyy HH:mm:ss z",
            // locale =
            Locale.US,
        ).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
    return sdf.format(Date(expiresDate))
}

/**
 * Returns a new manager that acts on the WebView it gets attached to, the one showing the
 * [dev.nucleusframework.webview.web.WebViewState] that owns it; until then, calls do nothing.
 */
@Suppress("FunctionName") // Builder Function
public actual fun WebViewCookieManager(): CookieManager = DesktopCookieManager()
