package dev.nucleusframework.mediaplayer.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

private val logger = TaggedLogger("HeaderProxy")

/**
 * Media Foundation and AVFoundation send no request headers of ours: a source opened with headers
 * goes through this loopback proxy, which adds them to every request it forwards. The proxied URL
 * keeps the original path under a per-source prefix, so the relative URLs an HLS playlist holds
 * (its variants, segments, keys) resolve to the proxy too and carry the headers; absolute URLs to
 * another host bypass it. Byte ranges, status codes and the body pass through untouched.
 *
 * It also gives an extensionless manifest URL the extension Media Foundation recognizes its
 * format by ([uriFor]'s `manifestExtension`): the proxied manifest path gets it, and the proxy
 * maps that one path back to the original.
 */
internal object HeaderProxy {
    private class Route(
        val origin: String, // scheme://host[:port]
        val headers: Map<String, String>,
        val alias: String? = null, // the manifest's proxied path, with the extension added
        val aliased: String? = null, // the manifest's original path
    )

    private val routes = ConcurrentHashMap<String, Route>()
    private val nextRoute = AtomicLong()
    private val client: HttpClient by lazy {
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
    }

    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = Executors.newCachedThreadPool { r -> Thread(r, "media-header-proxy").apply { isDaemon = true } }
            createContext("/") { exchange -> exchange.use(::forward) }
            start()
        }
    }

    /**
     * [uri] itself when it is not HTTP, or has no headers and needs no [manifestExtension];
     * otherwise its URL through the proxy. With [manifestExtension] (`.m3u8`, `.mpd`), a path
     * that does not end with it gets it in the proxied URL.
     */
    fun uriFor(
        uri: String,
        headers: Map<String, String>,
        manifestExtension: String? = null,
    ): String {
        if (!(uri.startsWith("http://", true) || uri.startsWith("https://", true))) return uri
        val target = URI(uri)
        val path = target.rawPath.orEmpty()
        val extension = manifestExtension?.takeUnless { path.endsWith(it, ignoreCase = true) }
        if (headers.isEmpty() && extension == null) return uri
        val origin = "${target.scheme}://${target.rawAuthority}"
        val key = "r${nextRoute.incrementAndGet()}"
        val alias = extension?.let { path + it }
        routes[key] = Route(origin, headers, alias, path.takeIf { alias != null })
        val query = target.rawQuery?.let { "?$it" }.orEmpty()
        return "http://127.0.0.1:${server.address.port}/$key${alias ?: path}$query"
    }

    private fun forward(exchange: HttpExchange) {
        val path = exchange.requestURI.rawPath.trimStart('/')
        val key = path.substringBefore('/')
        val route = routes[key]
        if (route == null) {
            exchange.sendResponseHeaders(HTTP_NOT_FOUND, -1)
            return
        }
        val query =
            exchange.requestURI.rawQuery
                ?.let { "?$it" }
                .orEmpty()
        val rest = "/" + path.substringAfter('/', "")
        val target = URI(route.origin + (if (rest == route.alias) route.aliased else rest) + query)
        val request = HttpRequest.newBuilder(target).method(exchange.requestMethod, HttpRequest.BodyPublishers.noBody())
        exchange.requestHeaders.getFirst("Range")?.let { request.header("Range", it) }
        route.headers.forEach { (name, value) -> request.setHeader(name, value) }
        try {
            val response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
            for (name in listOf("Content-Type", "Content-Range", "Accept-Ranges", "Content-Length")) {
                response.headers().firstValue(name).ifPresent { exchange.responseHeaders.add(name, it) }
            }
            val length = response.headers().firstValueAsLong("Content-Length").orElse(0L)
            exchange.sendResponseHeaders(response.statusCode(), if (length > 0) length else 0)
            response.body().use { body -> body.copyTo(exchange.responseBody) }
        } catch (e: IOException) {
            // The origin cannot be reached: the engine sees the connection fail, as it would.
            logger.d { "proxy: $target failed: $e" }
            exchange.close()
        }
    }
}

private const val HTTP_NOT_FOUND = 404
