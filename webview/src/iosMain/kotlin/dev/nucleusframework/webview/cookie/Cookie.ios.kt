package dev.nucleusframework.webview.cookie

/** Formats [expiresDate] as the GMT date of a cookie's `Expires` attribute. */
public actual fun getCookieExpirationDate(expiresDate: Long): String = formatCookieExpirationDate(expiresDate)

/** Returns the shared manager over the default `WKWebsiteDataStore` cookie store. */
@Suppress("FunctionName") // Builder Function
public actual fun WebViewCookieManager(): CookieManager = IOSCookieManager
