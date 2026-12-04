package dev.nucleusframework.webview.cookie

import kotlinx.coroutines.test.runTest
import platform.Foundation.NSDate
import platform.Foundation.NSHTTPCookie
import platform.Foundation.timeIntervalSince1970
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies #1006 on the iOS simulator against real Foundation [NSHTTPCookie] / [NSDate] /
 * [platform.Foundation.NSURLComponents] instances:
 * - [Cookie.expiresDate] milliseconds <-> [NSDate] seconds conversion
 * - Host-only domain derivation when [Cookie.domain] is null or blank
 * - Parsed host, path, and scheme matching in [IOSCookieManagerImpl.getCookies] and
 *   [IOSCookieManagerImpl.removeCookies]
 */
class IOSCookieManagerTest {
    private class InMemoryNativeCookieStore : NativeCookieStore {
        val cookies: MutableList<NSHTTPCookie> = mutableListOf()

        override fun getAllCookies(completionHandler: (List<NSHTTPCookie>) -> Unit) {
            completionHandler(cookies.toList())
        }

        override fun setCookie(
            cookie: NSHTTPCookie,
            completionHandler: () -> Unit,
        ) {
            cookies.removeAll { existing ->
                existing.name == cookie.name &&
                    existing.domain.equals(cookie.domain, ignoreCase = true) &&
                    existing.path == cookie.path
            }
            cookies.add(cookie)
            completionHandler()
        }

        override fun deleteCookie(
            cookie: NSHTTPCookie,
            completionHandler: () -> Unit,
        ) {
            cookies.remove(cookie)
            completionHandler()
        }
    }

    @Test
    fun expiresDateUsesMillisecondsAndStoresSecondsInFoundation() =
        runTest {
            val store = InMemoryNativeCookieStore()
            val manager = IOSCookieManagerImpl(store)
            // 30 days ahead (within iOS's 400-day RFC 6265bis cap so Foundation does not clamp it).
            val expiresSeconds = NSDate().timeIntervalSince1970.roundToLong() + 30L * 24L * 60L * 60L
            val expiresMs = expiresSeconds * 1000L

            manager.setCookie(
                url = "https://expires.example.test/",
                cookie =
                    Cookie(
                        name = "exp",
                        value = "v1",
                        domain = "expires.example.test",
                        path = "/",
                        expiresDate = expiresMs,
                    ),
            )

            // Verify NSHTTPCookie stored epoch seconds, not milliseconds.
            val nativeCookie = store.cookies.single()
            val nativeSeconds = nativeCookie.expiresDate?.timeIntervalSince1970
            assertNotNull(nativeSeconds)
            assertEquals(expiresSeconds.toDouble(), nativeSeconds, 1.0)
            assertFalse(nativeCookie.isSessionOnly())

            // Verify reading back converts seconds back to milliseconds.
            val readBack = manager.getCookies("https://expires.example.test/").single()
            assertEquals(expiresMs, readBack.expiresDate)
            assertFalse(readBack.isSessionOnly)
        }

    @Test
    fun hostOnlyCookieDerivesDomainFromUrlWhenNullOrBlank() =
        runTest {
            val store = InMemoryNativeCookieStore()
            val manager = IOSCookieManagerImpl(store)

            manager.setCookie(
                url = "https://hostonly.example.test:8443/dashboard",
                cookie = Cookie(name = "host_null", value = "a", domain = null),
            )
            manager.setCookie(
                url = "https://hostonly.example.test/dashboard",
                cookie = Cookie(name = "host_blank", value = "b", domain = "   "),
            )

            assertEquals(listOf("hostonly.example.test", "hostonly.example.test"), store.cookies.map { it.domain })

            val cookies = manager.getCookies("https://hostonly.example.test/dashboard")
            assertEquals("a", cookies.firstOrNull { it.name == "host_null" }?.value)
            assertEquals("hostonly.example.test", cookies.firstOrNull { it.name == "host_null" }?.domain)
            assertEquals("b", cookies.firstOrNull { it.name == "host_blank" }?.value)
            assertEquals("hostonly.example.test", cookies.firstOrNull { it.name == "host_blank" }?.domain)
        }

    @Test
    fun setCookieWithoutDomainAndInvalidUrlFailsInsteadOfStoringEmptyDomain() =
        runTest {
            val store = InMemoryNativeCookieStore()
            val manager = IOSCookieManagerImpl(store)

            assertFailsWith<IllegalArgumentException> {
                manager.setCookie(
                    url = "about:blank",
                    cookie = Cookie(name = "bad", value = "1", domain = null),
                )
            }
            assertTrue(store.cookies.isEmpty())
        }

    @Test
    fun domainMatchingRejectsSubstringsAndHonorsDomainBoundaries() =
        runTest {
            val store = InMemoryNativeCookieStore()
            val manager = IOSCookieManagerImpl(store)

            manager.setCookie(
                url = "https://example.test/",
                cookie = Cookie(name = "dom", value = "1", domain = ".example.test", path = "/"),
            )

            assertTrue(manager.getCookies("https://example.test/").any { it.name == "dom" })
            assertTrue(manager.getCookies("https://sub.example.test/").any { it.name == "dom" })
            assertTrue(manager.getCookies("https://a.b.example.test/").any { it.name == "dom" })
            assertTrue(manager.getCookies("HTTPS://SUB.EXAMPLE.TEST/").any { it.name == "dom" })

            // False positives with naive url.contains(domain):
            assertFalse(manager.getCookies("https://notexample.test/").any { it.name == "dom" })
            assertFalse(manager.getCookies("https://evil.test/example.test").any { it.name == "dom" })
            assertFalse(manager.getCookies("https://evil.test/?next=example.test").any { it.name == "dom" })
            assertFalse(manager.getCookies("https://example.test.evil.test/").any { it.name == "dom" })
            assertTrue(manager.getCookies("about:blank").isEmpty())
            assertTrue(manager.getCookies("").isEmpty())
        }

    @Test
    fun pathMatchingFollowsCookiePathRules() =
        runTest {
            val store = InMemoryNativeCookieStore()
            val manager = IOSCookieManagerImpl(store)

            manager.setCookie(
                url = "https://path.example.test/app",
                cookie = Cookie(name = "p_app", value = "1", domain = "path.example.test", path = "/app"),
            )
            manager.setCookie(
                url = "https://path.example.test/dir/",
                cookie = Cookie(name = "p_dir", value = "2", domain = "path.example.test", path = "/dir/"),
            )

            assertTrue(manager.getCookies("https://path.example.test/app").any { it.name == "p_app" })
            assertTrue(manager.getCookies("https://path.example.test/app/").any { it.name == "p_app" })
            assertTrue(manager.getCookies("https://path.example.test/app/page").any { it.name == "p_app" })
            assertFalse(manager.getCookies("https://path.example.test/application").any { it.name == "p_app" })
            assertFalse(manager.getCookies("https://path.example.test/").any { it.name == "p_app" })
            assertFalse(manager.getCookies("https://path.example.test").any { it.name == "p_app" })

            // Trailing slash preserved via NSURLComponents (NSURL.path would have stripped it).
            assertTrue(manager.getCookies("https://path.example.test/dir/").any { it.name == "p_dir" })
            assertTrue(manager.getCookies("https://path.example.test/dir/sub").any { it.name == "p_dir" })
            assertFalse(manager.getCookies("https://path.example.test/dir").any { it.name == "p_dir" })
        }

    @Test
    fun secureHttpOnlyAndSameSiteAttributesRoundTrip() =
        runTest {
            val store = InMemoryNativeCookieStore()
            val manager = IOSCookieManagerImpl(store)

            manager.setCookie(
                url = "https://secure.example.test/",
                cookie =
                    Cookie(
                        name = "sec",
                        value = "1",
                        domain = "secure.example.test",
                        isSecure = true,
                        isHttpOnly = true,
                        sameSite = Cookie.HTTPCookieSameSitePolicy.STRICT,
                    ),
            )
            manager.setCookie(
                url = "https://secure.example.test/",
                cookie = Cookie(name = "plain", value = "2", domain = "secure.example.test"),
            )

            val httpsCookies = manager.getCookies("https://secure.example.test/")
            val sec = httpsCookies.firstOrNull { it.name == "sec" }
            assertNotNull(sec)
            assertEquals(true, sec.isSecure)
            assertEquals(true, sec.isHttpOnly)
            assertEquals(Cookie.HTTPCookieSameSitePolicy.STRICT, sec.sameSite)

            val plain = httpsCookies.firstOrNull { it.name == "plain" }
            assertNotNull(plain)
            assertEquals(false, plain.isSecure)
            assertEquals(false, plain.isHttpOnly)
            assertNull(plain.sameSite)

            // Secure cookie must not be returned for plain HTTP.
            val httpCookies = manager.getCookies("http://secure.example.test/")
            assertFalse(httpCookies.any { it.name == "sec" })
            assertTrue(httpCookies.any { it.name == "plain" })
        }

    @Test
    fun removeCookiesUsesDomainAndPathMatchingAndRemoveAllClearsStore() =
        runTest {
            val store = InMemoryNativeCookieStore()
            val manager = IOSCookieManagerImpl(store)

            manager.setCookie(
                url = "https://remove.example.test/app",
                cookie = Cookie(name = "dom_rm", value = "1", domain = ".remove.example.test", path = "/app"),
            )
            manager.setCookie(
                url = "https://other.example.test/",
                cookie = Cookie(name = "keep", value = "2", domain = "other.example.test", path = "/"),
            )

            // Unrelated host / path containing the domain string must not delete it.
            manager.removeCookies("https://notremove.example.test/app")
            manager.removeCookies("https://evil.test/remove.example.test/app")
            manager.removeCookies("https://remove.example.test/other")
            assertTrue(manager.getCookies("https://remove.example.test/app").any { it.name == "dom_rm" })

            // Matching URL (without leading dot) deletes the domain cookie, leaving other domains intact.
            manager.removeCookies("https://remove.example.test/app/sub")
            assertFalse(manager.getCookies("https://remove.example.test/app").any { it.name == "dom_rm" })
            assertTrue(manager.getCookies("https://other.example.test/").any { it.name == "keep" })

            manager.removeAllCookies()
            assertTrue(store.cookies.isEmpty())
        }

    @Test
    fun domainMatchesRejectsEmptyAndDotOnlyDomains() {
        assertFalse(domainMatches("example.test", ""))
        assertFalse(domainMatches("example.test", "."))
        assertFalse(domainMatches("", "example.test"))
    }
}
