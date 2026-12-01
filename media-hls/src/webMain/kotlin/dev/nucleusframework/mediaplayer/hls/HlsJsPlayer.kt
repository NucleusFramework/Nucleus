@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.mediaplayer.hls

import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TrackType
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
        headers: Map<String, String>,
        events: WebStreamEvents,
    ): WebStream = HlsJsStream(video, uri, headers, events)
}

private class HlsJsStream(
    video: HTMLVideoElement,
    uri: String,
    headers: Map<String, String>,
    events: WebStreamEvents,
) : WebStream {
    private var released = false
    private var hls: JsAny? = null

    init {
        loadHls(
            video,
            uri,
            headers.entries.joinToString("\n") { "${it.key}\t${it.value}" },
            onAttached = { instance ->
                when {
                    released -> instance?.let(::destroyHls)
                    instance != null -> hls = instance
                    else -> events.onUnsupported()
                }
            },
            onTracks = { encoded -> if (!released) events.onTracks(decodeTracks(encoded)) },
            onCues = { encoded ->
                if (!released) events.onCues(if (encoded.isEmpty()) emptyList() else encoded.split(CUE_SEPARATOR))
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

    // A track id is "<v|a|t>:<index>": a level, an audio track, a subtitle track of hls.js.
    override fun selectTrack(id: String) {
        val instance = hls ?: return
        val index = id.substringAfter(':').toIntOrNull() ?: return
        selectHlsTrack(instance, id.substringBefore(':'), index)
    }

    override fun clearTrackSelection(type: TrackType) {
        val instance = hls ?: return
        selectHlsTrack(
            instance,
            when (type) {
                TrackType.VIDEO -> "v"
                TrackType.AUDIO -> "a"
                TrackType.TEXT -> "t"
            },
            -1,
        )
    }
}

private const val TRACK_FIELDS = 8

private const val CUE_SEPARATOR = "\u0001"

/** Tracks as the JavaScript of [loadHls] writes them: one per line, fields split by a tab. */
private fun decodeTracks(encoded: String): List<MediaTrack> =
    encoded.lines().filter { it.isNotBlank() }.mapNotNull { line ->
        val f = line.split('\t')
        if (f.size < TRACK_FIELDS) return@mapNotNull null
        MediaTrack(
            id = f[0],
            type =
                when (f[0].substringBefore(':')) {
                    "v" -> TrackType.VIDEO
                    "a" -> TrackType.AUDIO
                    else -> TrackType.TEXT
                },
            label = f[1].ifEmpty { null },
            language = f[2].ifEmpty { null },
            width = f[3].toIntOrNull() ?: 0,
            height = f[4].toIntOrNull() ?: 0,
            bitrate = f[5].toIntOrNull() ?: 0,
            selected = f[6] == "1",
        )
    }

/**
 * Plays track [index] of [kind] (v: a level, -1 adaptive; a: an audio track, -1 the default one;
 * t: a subtitle track, -1 none).
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun selectHlsTrack(
    hls: JsAny,
    kind: String,
    index: Int,
): Unit =
    js(
        """(function () {
            if (kind === 'v') { hls.currentLevel = index; }
            else if (kind === 'a') {
                if (index >= 0) { hls.audioTrack = index; }
                else { var d = hls.audioTracks.findIndex(function (t) { return t.default; }); hls.audioTrack = d < 0 ? 0 : d; }
            }
            else { hls.subtitleTrack = index; }
            if (hls.__nucleusTracks) hls.__nucleusTracks();
            if (hls.__nucleusCues) hls.__nucleusCues();
        })()""",
    )

private const val KIND_SOURCE = 1
private const val KIND_NETWORK = 2
private const val KIND_CODEC = 3

/**
 * Loads hls.js (on first use) and plays [url] in [video] through it, handing the instance to
 * [onAttached]; null when the browser has no MSE or hls.js cannot load. A fatal error, or any
 * HTTP 4xx answer, goes to [onFatal]: an HTTP error status means the source (1), no answer the
 * network (2), a media error the codec (3), anything else unknown (4).
 */
@Suppress("UnusedParameter", "LongParameterList") // read by the JavaScript body
private fun loadHls(
    video: HTMLVideoElement,
    url: String,
    headers: String,
    onAttached: (JsAny?) -> Unit,
    onTracks: (String) -> Unit,
    onCues: (String) -> Unit,
    onFatal: (Int, Int, String) -> Unit,
): Unit =
    js(
        """import('hls.js').then(function (m) {
            var Hls = m.default || m;
            if (!Hls.isSupported()) { onAttached(null); return; }
            // A live playlist has no end: its duration is Infinity, as for a native live stream.
            // Subtitles are loaded but not drawn by the browser (the element is not in the page):
            // their cues go to Compose.
            // The request headers (one "name<TAB>value" per line) on every request: playlists, segments.
            var extra = [];
            headers.split('\n').forEach(function (line) {
                var i = line.indexOf('\t');
                if (i > 0) extra.push([line.substring(0, i), line.substring(i + 1)]);
            });
            var hls = new Hls({
                liveDurationInfinity: true,
                subtitleDisplay: false,
                xhrSetup: function (xhr) { extra.forEach(function (h) { xhr.setRequestHeader(h[0], h[1]); }); },
            });
            // Tracks, one per line: id, label, language, width, height, bitrate, selected, kind.
            hls.__nucleusTracks = function () {
                var lines = [];
                var playing = hls.currentLevel >= 0 ? hls.currentLevel : hls.loadLevel;
                (hls.levels || []).forEach(function (l, i) {
                    lines.push(['v:' + i, l.name || '', '', l.width || 0, l.height || 0, l.bitrate || 0, i === playing ? 1 : 0, 'v'].join('\t'));
                });
                (hls.audioTracks || []).forEach(function (t, i) {
                    lines.push(['a:' + i, t.name || '', t.lang || '', 0, 0, 0, i === hls.audioTrack ? 1 : 0, 'a'].join('\t'));
                });
                (hls.subtitleTracks || []).forEach(function (t, i) {
                    lines.push(['t:' + i, t.name || '', t.lang || '', 0, 0, 0, i === hls.subtitleTrack ? 1 : 0, 't'].join('\t'));
                });
                onTracks(lines.join('\n'));
            };
            // The active cues of the selected subtitle track, from the TextTrack hls.js made for it.
            hls.__nucleusCues = function () {
                var texts = [];
                if (hls.subtitleTrack >= 0) {
                    for (var i = 0; i < video.textTracks.length; i++) {
                        var tt = video.textTracks[i];
                        if (tt.mode === 'disabled') tt.mode = 'hidden';
                        var active = tt.activeCues;
                        if (!active || tt.kind === 'metadata') continue;
                        for (var j = 0; j < active.length; j++) if (active[j].text) texts.push(active[j].text);
                    }
                }
                onCues(texts.join('\u0001'));
            };
            [Hls.Events.MANIFEST_PARSED, Hls.Events.LEVEL_SWITCHED, Hls.Events.AUDIO_TRACK_SWITCHED,
             Hls.Events.SUBTITLE_TRACK_SWITCH, Hls.Events.AUDIO_TRACKS_UPDATED, Hls.Events.SUBTITLE_TRACKS_UPDATED]
                .forEach(function (e) { hls.on(e, hls.__nucleusTracks); });
            hls.on(Hls.Events.SUBTITLE_FRAG_PROCESSED, hls.__nucleusCues);
            ['timeupdate', 'seeked'].forEach(function (e) { video.addEventListener(e, hls.__nucleusCues); });
            video.textTracks.addEventListener('addtrack', function (ev) {
                ev.track.addEventListener('cuechange', hls.__nucleusCues);
            });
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
