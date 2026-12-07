package dev.nucleusframework.webview.cookie

import dev.nucleusframework.webview.util.KLogger
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSHTTPCookie
import platform.Foundation.NSHTTPCookieDomain
import platform.Foundation.NSHTTPCookieExpires
import platform.Foundation.NSHTTPCookieMaximumAge
import platform.Foundation.NSHTTPCookieName
import platform.Foundation.NSHTTPCookiePath
import platform.Foundation.NSHTTPCookieSameSiteLax
import platform.Foundation.NSHTTPCookieSameSitePolicy
import platform.Foundation.NSHTTPCookieSameSiteStrict
import platform.Foundation.NSHTTPCookieSecure
import platform.Foundation.NSHTTPCookieValue
import platform.Foundation.NSLocale
import platform.Foundation.NSThread
import platform.Foundation.NSTimeZone
import platform.Foundation.NSURL
import platform.Foundation.NSURLComponents
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.timeZoneForSecondsFromGMT
import platform.Foundation.timeZoneWithName
import platform.WebKit.WKHTTPCookieStore
import platform.WebKit.WKWebsiteDataStore
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume
import kotlin.math.roundToLong

private const val MILLIS_PER_SECOND = 1000.0
private const val HTTP_ONLY_KEY = "HttpOnly"
private const val SAME_SITE_NONE = "None"
private const val TRUE_VALUE = "TRUE"

internal interface NativeCookieStore {
    fun getAllCookies(completionHandler: (List<NSHTTPCookie>) -> Unit)

    fun setCookie(
        cookie: NSHTTPCookie,
        completionHandler: () -> Unit,
    )

    fun deleteCookie(
        cookie: NSHTTPCookie,
        completionHandler: () -> Unit,
    )
}

private class WKCookieStoreAdapter : NativeCookieStore {
    private val cookieStore: WKHTTPCookieStore by lazy {
        WKWebsiteDataStore.defaultDataStore().httpCookieStore
    }

    private inline fun onMainThread(crossinline block: () -> Unit) {
        if (NSThread.isMainThread) {
            block()
        } else {
            dispatch_async(dispatch_get_main_queue()) { block() }
        }
    }

    override fun getAllCookies(completionHandler: (List<NSHTTPCookie>) -> Unit) {
        onMainThread {
            cookieStore.getAllCookies { cookies ->
                completionHandler(cookies?.filterIsInstance<NSHTTPCookie>().orEmpty())
            }
        }
    }

    override fun setCookie(
        cookie: NSHTTPCookie,
        completionHandler: () -> Unit,
    ) {
        onMainThread {
            cookieStore.setCookie(cookie, completionHandler = completionHandler)
        }
    }

    override fun deleteCookie(
        cookie: NSHTTPCookie,
        completionHandler: () -> Unit,
    ) {
        onMainThread {
            cookieStore.deleteCookie(cookie, completionHandler = completionHandler)
        }
    }
}

internal data class ParsedCookieUrl(
    val scheme: String,
    val host: String,
    val path: String,
)

internal fun parseCookieUrl(url: String): ParsedCookieUrl? {
    if (url.isBlank()) return null
    val components =
        NSURLComponents.componentsWithString(url)
            ?: NSURL.URLWithString(url)?.let { NSURLComponents.componentsWithURL(it, resolvingAgainstBaseURL = false) }
            ?: return null
    val host = components.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    val scheme = components.scheme?.lowercase().orEmpty()
    val path = components.path?.takeIf { it.isNotEmpty() } ?: "/"
    return ParsedCookieUrl(scheme = scheme, host = host, path = path)
}

internal fun domainMatches(
    requestHost: String,
    cookieDomain: String,
): Boolean {
    val normalizedHost = requestHost.lowercase()
    val normalizedDomain = cookieDomain.lowercase().removePrefix(".")
    if (normalizedHost.isEmpty() || normalizedDomain.isEmpty()) return false
    return normalizedHost == normalizedDomain || normalizedHost.endsWith(".$normalizedDomain")
}

internal fun pathMatches(
    requestPath: String,
    cookiePath: String,
): Boolean {
    val normalizedRequestPath = requestPath.ifEmpty { "/" }
    val normalizedCookiePath = cookiePath.ifEmpty { "/" }
    if (!normalizedRequestPath.startsWith(normalizedCookiePath)) return false
    if (normalizedRequestPath.length == normalizedCookiePath.length) return true
    return normalizedCookiePath.endsWith("/") || normalizedRequestPath[normalizedCookiePath.length] == '/'
}

internal fun cookieMatchesUrl(
    cookie: NSHTTPCookie,
    url: ParsedCookieUrl,
): Boolean {
    if (!domainMatches(url.host, cookie.domain)) return false
    if (!pathMatches(url.path, cookie.path)) return false
    if (cookie.isSecure() && url.scheme != "https") return false
    return true
}

internal fun toNativeCookie(
    url: String,
    cookie: Cookie,
): NSHTTPCookie? {
    val domain =
        (cookie.domain?.trim()?.takeIf { it.isNotEmpty() } ?: parseCookieUrl(url)?.host)
            ?.takeIf { it.removePrefix(".").isNotEmpty() }
            ?: return null
    val path = cookie.path?.takeIf { it.isNotEmpty() } ?: "/"
    val properties =
        buildMap<Any?, Any> {
            put(NSHTTPCookieName, cookie.name)
            put(NSHTTPCookieValue, cookie.value)
            put(NSHTTPCookieDomain, domain)
            put(NSHTTPCookiePath, path)
            cookie.expiresDate?.let { expiresMs ->
                put(NSHTTPCookieExpires, NSDate.dateWithTimeIntervalSince1970(expiresMs.toDouble() / MILLIS_PER_SECOND))
            }
            cookie.maxAge?.let { maxAge ->
                put(NSHTTPCookieMaximumAge, maxAge.toString())
            }
            if (cookie.isSecure == true) {
                put(NSHTTPCookieSecure, TRUE_VALUE)
            }
            if (cookie.isHttpOnly == true) {
                put(HTTP_ONLY_KEY, TRUE_VALUE)
            }
            val sameSiteValue =
                when (cookie.sameSite) {
                    Cookie.HTTPCookieSameSitePolicy.LAX -> NSHTTPCookieSameSiteLax
                    Cookie.HTTPCookieSameSitePolicy.STRICT -> NSHTTPCookieSameSiteStrict
                    Cookie.HTTPCookieSameSitePolicy.NONE -> SAME_SITE_NONE
                    null -> null
                }
            if (sameSiteValue != null) {
                put(NSHTTPCookieSameSitePolicy, sameSiteValue)
            }
        }
    return NSHTTPCookie.cookieWithProperties(properties)
}

internal fun NSHTTPCookie.toCookie(): Cookie =
    Cookie(
        name = name,
        value = value,
        domain = domain,
        path = path,
        expiresDate = expiresDate?.let { (it.timeIntervalSince1970 * MILLIS_PER_SECOND).roundToLong() },
        isSessionOnly = isSessionOnly(),
        sameSite =
            when (sameSitePolicy?.lowercase()) {
                "strict" -> Cookie.HTTPCookieSameSitePolicy.STRICT
                "lax" -> Cookie.HTTPCookieSameSitePolicy.LAX
                "none" -> Cookie.HTTPCookieSameSitePolicy.NONE
                else -> null
            },
        isSecure = isSecure(),
        isHttpOnly = isHTTPOnly(),
        maxAge = null,
    )

internal class IOSCookieManagerImpl(
    private val cookieStore: NativeCookieStore = WKCookieStoreAdapter(),
) : CookieManager {
    override suspend fun getCookies(url: String): List<Cookie> {
        val parsedUrl = parseCookieUrl(url) ?: return emptyList()
        return getAllNativeCookies()
            .filter { cookie -> cookieMatchesUrl(cookie, parsedUrl) }
            .map { cookie -> cookie.toCookie() }
    }

    override suspend fun removeAllCookies() {
        val cookies = getAllNativeCookies()
        cookies.forEach { cookie -> deleteNativeCookie(cookie) }
        KLogger.d(tag = "IOSCookieManager") { "removeAllCookies count=${cookies.size}" }
    }

    override suspend fun removeCookies(url: String) {
        val parsedUrl = parseCookieUrl(url) ?: return
        val matching = getAllNativeCookies().filter { cookie -> cookieMatchesUrl(cookie, parsedUrl) }
        matching.forEach { cookie -> deleteNativeCookie(cookie) }
        KLogger.d(tag = "IOSCookieManager") { "removeCookies url=$url count=${matching.size}" }
    }

    override suspend fun setCookie(
        url: String,
        cookie: Cookie,
    ) {
        val nativeCookie =
            toNativeCookie(url, cookie)
                ?: throw IllegalArgumentException("Cookie properties are invalid.")
        suspendCancellableCoroutine { continuation ->
            cookieStore.setCookie(nativeCookie) {
                if (continuation.isActive) {
                    continuation.resume(Unit)
                }
                KLogger.d(tag = "IOSCookieManager") { "setCookie $cookie" }
            }
        }
    }

    private suspend fun getAllNativeCookies(): List<NSHTTPCookie> =
        suspendCancellableCoroutine { continuation ->
            cookieStore.getAllCookies { cookies ->
                if (continuation.isActive) {
                    continuation.resume(cookies)
                }
            }
        }

    private suspend fun deleteNativeCookie(cookie: NSHTTPCookie) {
        suspendCancellableCoroutine { continuation ->
            cookieStore.deleteCookie(cookie) {
                if (continuation.isActive) {
                    continuation.resume(Unit)
                }
            }
        }
    }
}

internal object IOSCookieManager : CookieManager by IOSCookieManagerImpl()

internal fun formatCookieExpirationDate(expiresDate: Long): String {
    val date = NSDate.dateWithTimeIntervalSince1970(expiresDate.toDouble() / MILLIS_PER_SECOND)
    val dateFormatter =
        NSDateFormatter().apply {
            dateFormat = "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
            locale = NSLocale(localeIdentifier = "en_US_POSIX")
            timeZone = NSTimeZone.timeZoneWithName("GMT") ?: NSTimeZone.timeZoneForSecondsFromGMT(0)
        }
    return dateFormatter.stringFromDate(date)
}
