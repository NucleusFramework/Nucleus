@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.mediaplayer.hls

import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.web.WebStream
import dev.nucleusframework.mediaplayer.web.WebStreamEvents
import dev.nucleusframework.mediaplayer.web.WebStreamingPlayer
import org.w3c.dom.HTMLVideoElement
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

/**
 * HLS through hls.js over MSE, the same in every browser that has MSE (Chrome's own HLS has no
 * usable live support, Firefox has none); the element plays it natively where there is no MSE.
 * hls.js is imported on the first `.m3u8` only.
 */
internal object HlsJsPlayer : WebStreamingPlayer {
    override fun handles(uri: String): Boolean =
        uri.substringBefore('#').substringBefore('?').endsWith(".m3u8", ignoreCase = true)

    override fun attach(
        video: HTMLVideoElement,
        uri: String,
        events: WebStreamEvents,
    ): WebStream = HlsJsStream(video, uri, events)
}

private class HlsJsStream(
    video: HTMLVideoElement,
    uri: String,
    events: WebStreamEvents,
) : WebStream {
    private var released = false
    private var hls: JsAny? = null

    init {
        loadHls(
            video,
            uri,
            onAttached = { instance ->
                when {
                    released -> instance?.let(::destroyHls)
                    instance != null -> hls = instance
                    else -> events.onUnsupported()
                }
            },
            onFatal = { kind, status, details ->
                if (!released) {
                    val message = "HLS $details${if (status > 0) " (HTTP $status)" else ""}"
                    events.onError(
                        when (kind) {
                            KIND_SOURCE -> VideoPlayerError.SourceError(message)
                            KIND_NETWORK -> VideoPlayerError.NetworkError(message)
                            KIND_CODEC -> VideoPlayerError.CodecError(message)
                            else -> VideoPlayerError.UnknownError(message)
                        },
                    )
                }
            },
        )
    }

    override fun release() {
        if (released) return
        released = true
        hls?.let(::destroyHls)
        hls = null
    }
}

private const val KIND_SOURCE = 1
private const val KIND_NETWORK = 2
private const val KIND_CODEC = 3

/**
 * Loads hls.js (on first use) and plays [url] in [video] through it, handing the instance to
 * [onAttached]; null when the browser has no MSE or hls.js cannot load. A fatal error, or any
 * HTTP 4xx answer, goes to [onFatal]: an HTTP error status means the source (1), no answer the
 * network (2), a media error the codec (3), anything else unknown (4).
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun loadHls(
    video: HTMLVideoElement,
    url: String,
    onAttached: (JsAny?) -> Unit,
    onFatal: (Int, Int, String) -> Unit,
): Unit =
    js(
        """import('hls.js').then(function (m) {
            var Hls = m.default || m;
            if (!Hls.isSupported()) { onAttached(null); return; }
            // A live playlist has no end: its duration is Infinity, as for a native live stream.
            var hls = new Hls({ liveDurationInfinity: true });
            hls.on(Hls.Events.ERROR, function (event, data) {
                var status = data.response && typeof data.response.code === 'number' ? data.response.code : 0;
                // An HTTP 4xx is final, as on every other engine: hls.js would retry a missing
                // segment for minutes, switching to the same variant again and again.
                var refused = data.type === Hls.ErrorTypes.NETWORK_ERROR && status >= 400 && status < 500;
                if (!data.fatal && !refused) return;
                var kind = data.type === Hls.ErrorTypes.MEDIA_ERROR ? 3
                    : status >= 400 ? 1
                    : data.type === Hls.ErrorTypes.NETWORK_ERROR ? 2 : 4;
                hls.destroy();
                onFatal(kind, status, String(data.details));
            });
            hls.loadSource(url);
            hls.attachMedia(video);
            onAttached(hls);
        }, function () { onAttached(null); })""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun destroyHls(hls: JsAny): Unit = js("hls.destroy()")
