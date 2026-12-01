package dev.nucleusframework.webview.cookie

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Formats [expiresDate] as the GMT date of a cookie's `Expires` attribute. */
public actual fun getCookieExpirationDate(expiresDate: Long): String {
    val sdf =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
    return sdf.format(Date(expiresDate))
}

/** Returns the process-wide manager over `android.webkit.CookieManager`. */
@Suppress("FunctionName") // Builder Function
public actual fun WebViewCookieManager(): CookieManager = AndroidCookieManager
