@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.mediaplayer.dash

import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.TimedMetadata
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.subtitle.StyledCueCodec
import dev.nucleusframework.mediaplayer.web.WebOffline
import dev.nucleusframework.mediaplayer.web.WebStream
import dev.nucleusframework.mediaplayer.web.WebStreamEvents
import dev.nucleusframework.mediaplayer.web.WebStreamingPlayer
import dev.nucleusframework.mediaplayer.web.decodeStreamTracks
import org.w3c.dom.HTMLVideoElement
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

/**
 * MPEG-DASH through dash.js over MSE (no browser plays an `.mpd` itself). dash.js is imported on
 * the first DASH stream.
 */
internal object DashJsPlayer : WebStreamingPlayer {
    override val format: AdaptiveFormat = AdaptiveFormat.DASH

    override fun handles(uri: String): Boolean =
        uri.substringBefore('#').substringBefore('?').endsWith(".mpd", ignoreCase = true)

    override fun attach(
        video: HTMLVideoElement,
        uri: String,
        headers: Map<String, String>,
        events: WebStreamEvents,
    ): WebStream = attachDashJs(video, uri, headers, events, smoothStreaming = false)
}

/**
 * Plays [uri] in [video] through dash.js, with its Microsoft Smooth Streaming plugin when
 * [smoothStreaming] (`media-smoothstreaming` plays Smooth Streaming this way).
 */
@InternalMediaPlayerApi
public fun attachDashJs(
    video: HTMLVideoElement,
    uri: String,
    headers: Map<String, String>,
    events: WebStreamEvents,
    smoothStreaming: Boolean,
): WebStream = DashJsStream(video, uri, headers, events, smoothStreaming)

private class DashJsStream(
    video: HTMLVideoElement,
    uri: String,
    headers: Map<String, String>,
    events: WebStreamEvents,
    smoothStreaming: Boolean,
) : WebStream {
    private var released = false
    private var player: JsAny? = null

    init {
        loadDash(
            video,
            uri,
            headers.entries.joinToString("\n") { "${it.key}\t${it.value}" },
            smoothStreaming,
            offlineOrigin = WebOffline.ORIGIN,
            offlineCache = WebOffline.CACHE,
            onAttached = { instance ->
                when {
                    released -> instance?.let(::resetDash)
                    instance != null -> player = instance
                    else -> events.onUnsupported()
                }
            },
            onTracks = { encoded -> if (!released) events.onTracks(decodeStreamTracks(encoded)) },
            onCues = { encoded -> if (!released) events.onStyledCues(StyledCueCodec.decode(encoded)) },
            onEvent = { scheme, value, id, data, timeMs, durationMs ->
                if (!released) {
                    events.onTimedMetadata(
                        TimedMetadata(scheme, value, id, data, timeMs.toLong(), durationMs.toLong()),
                    )
                }
            },
            onFatal = { kind, status, details ->
                if (!released) {
                    val format = if (smoothStreaming) "Smooth Streaming" else "DASH"
                    val message = "$format $details${if (status > 0) " (HTTP $status)" else ""}"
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

    override val bytesReceived: Long get() = player?.let { dashBytes(it).toLong() } ?: 0L

    // dash.js's throughput estimate of the video (else audio) segments, kbit/s, 0 before the first.
    override val downloadBitsPerSecond: Long get() =
        player?.let { (dashThroughputKbps(it) * BITS_PER_KBIT).toLong() }
            ?: 0L

    override fun release() {
        if (released) return
        released = true
        player?.let(::resetDash)
        player = null
    }

    // A track id is "<v|a|t>:<index>": a video representation, an audio track, a text track.
    override fun selectTrack(id: String) {
        val instance = player ?: return
        val index = id.substringAfter(':').toIntOrNull() ?: return
        selectDashTrack(instance, id.substringBefore(':'), index)
    }

    override fun clearTrackSelection(type: TrackType) {
        val instance = player ?: return
        selectDashTrack(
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

/**
 * Plays track [index] of [kind] (v: a video representation, -1 adaptive; a: an audio track, -1
 * the main one; t: a text track, -1 none).
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun selectDashTrack(
    player: JsAny,
    kind: String,
    index: Int,
): Unit =
    js(
        """(function () {
            if (kind === 'v') {
                player.updateSettings({ streaming: { abr: { autoSwitchBitrate: { video: index < 0 } } } });
                if (index >= 0) player.setRepresentationForTypeByIndex('video', index, true);
            } else if (kind === 'a') {
                var tracks = player.getTracksFor('audio');
                var t = index >= 0 ? tracks[index] : (tracks.find(function (x) {
                    return (x.roles || []).some(function (r) { return (r.value || r) === 'main'; });
                }) || tracks[0]);
                if (t) player.setCurrentTrack(t);
            } else {
                player.enableText(index >= 0);
                if (index >= 0) player.setTextTrack(index);
            }
            if (player.__nucleusTracks) player.__nucleusTracks();
            if (player.__nucleusCues) player.__nucleusCues();
        })()""",
    )

private const val KIND_SOURCE = 1
private const val KIND_NETWORK = 2
private const val KIND_CODEC = 3

/**
 * Loads dash.js (on first use, its MSS plugin first when [mss]: the player finds it on the
 * global `dashjs` object at `initialize`) and plays [url] in [video] through it, handing the player to
 * [onAttached]; null when the browser has no MSE or dash.js cannot load. A request under
 * [offlineOrigin] (a stream stored by `MediaDownloads`) is answered from Cache Storage
 * [offlineCache]: an object URL of the stored copy (its byte range sliced here), the response's URL
 * set back to the requested one so dash.js resolves the manifest's relative references against it.
 * Any HTTP 4xx answer, or
 * an error dash.js gives up on, goes to [onFatal]: an HTTP error status or an unusable manifest
 * means the source (1), no answer the network (2), media the browser cannot append or decode the
 * codec (3), anything else unknown (4).
 */
@Suppress("UnusedParameter", "LongParameterList", "LongMethod") // read by the JavaScript body, which is long
private fun loadDash(
    video: HTMLVideoElement,
    url: String,
    headers: String,
    mss: Boolean,
    offlineOrigin: String,
    offlineCache: String,
    onAttached: (JsAny?) -> Unit,
    onTracks: (String) -> Unit,
    onCues: (String) -> Unit,
    onEvent: (String, String, String, String, Double, Double) -> Unit,
    onFatal: (Int, Int, String) -> Unit,
): Unit =
    js(
        """(mss ? import('dashjs/mss') : Promise.resolve(null)).then(function () {
            return import('dashjs');
        }).then(function (m) {
            var dashjs = m.default || m;
            if (!dashjs.supportsMediaSource()) { onAttached(null); return; }
            var extra = [];
            headers.split('\n').forEach(function (line) {
                var i = line.indexOf('\t');
                if (i > 0) extra.push([line.substring(0, i), line.substring(i + 1)]);
            });
            var player = dashjs.MediaPlayer().create();
            var failed = false;
            var fail = function (kind, status, details) {
                if (failed) return;
                failed = true;
                setTimeout(function () { player.reset(); }, 0);
                onFatal(kind, status, details);
            };
            // Subtitles are loaded but not drawn by the browser (the element is not in the page):
            // their cues go to Compose. Off until one is selected, as everywhere.
            player.updateSettings({ streaming: { text: { defaultEnabled: false } } });
            // A stored stream: its keys are URLs under the offline origin, the query folded in.
            var offline = offlineOrigin + '/';
            var storedKey = function (url) {
                var q = url.indexOf('?');
                if (q < 0) return url;
                return url.substring(0, q) + '%3F' + url.substring(q + 1).replace(/\//g, '%2F').replace(/\?/g, '%3F');
            };
            // The request headers (one "name<TAB>value" per line) on every request: manifest, segments.
            player.addRequestInterceptor(function (request) {
                request.headers = request.headers || {};
                if (request.url && request.url.indexOf(offline) === 0) {
                    var range = /bytes=(\d+)-(\d*)/.exec(request.headers['Range'] || '');
                    return caches.open(offlineCache).then(function (c) { return c.match(storedKey(request.url)); })
                        .then(function (r) {
                            if (!r) return request;
                            return r.blob().then(function (b) {
                                if (range) {
                                    b = b.slice(Number(range[1]), range[2] ? Number(range[2]) + 1 : b.size);
                                    delete request.headers['Range'];
                                }
                                request.customData = request.customData || {};
                                request.customData.nucleusStoredUrl = request.url;
                                request.url = URL.createObjectURL(b);
                                return request;
                            });
                        }, function () { return request; });
                }
                extra.forEach(function (h) { request.headers[h[0]] = h[1]; });
                return Promise.resolve(request);
            });
            // An HTTP 4xx is final, as on every other engine: dash.js would retry it.
            player.addResponseInterceptor(function (response) {
                var stored = response && response.request && response.request.customData
                    && response.request.customData.nucleusStoredUrl;
                if (stored) {
                    URL.revokeObjectURL(response.request.url);
                    response.url = stored;
                }
                var status = response && response.status;
                if (status >= 400 && status < 500) fail(1, status, 'HTTP ' + (response.request && response.request.url));
                return Promise.resolve(response);
            });
            var E = dashjs.MediaPlayer.events;
            // Tracks, one per line: id, label, language, width, height, bitrate, selected.
            player.__nucleusTracks = function () {
                var lines = [];
                try {
                    var current = player.getCurrentRepresentationForType('video');
                    (player.getRepresentationsByType('video') || []).forEach(function (r, i) {
                        lines.push(['v:' + i, r.id || '', '', r.width || 0, r.height || 0, r.bandwidth || 0,
                            current && current.id === r.id ? 1 : 0].join('\t'));
                    });
                    var audio = player.getCurrentTrackFor('audio');
                    (player.getTracksFor('audio') || []).forEach(function (t, i) {
                        var label = t.labels && t.labels.length ? (t.labels[0].text || t.labels[0]) : '';
                        lines.push(['a:' + i, label, t.lang || '', 0, 0, 0, audio && audio.id === t.id && audio.index === t.index ? 1 : 0].join('\t'));
                    });
                    var text = player.getCurrentTextTrackIndex();
                    (player.getTracksFor('text') || []).forEach(function (t, i) {
                        var label = t.labels && t.labels.length ? (t.labels[0].text || t.labels[0]) : '';
                        lines.push(['t:' + i, label, t.lang || '', 0, 0, 0, i === text ? 1 : 0].join('\t'));
                    });
                } catch (e) { return; }
                onTracks(lines.join('\n'));
            };
            // A VTTCue in StyledCueCodec's form (see its KDoc): the text without its tags and
            // entities, the cue's layout, then the spans of <b>, <i> and <u> (other tags such as
            // <c>, <v>, <ruby> and timestamps are dropped). The codec's separators are blanked.
            var encodeCue = function (cue) {
                var raw = String(cue.text).replace(/[\u0001\u001e\u001f]/g, ' ');
                var entities = { amp: '&', lt: '<', gt: '>', nbsp: '\u00a0', lrm: '\u200e', rlm: '\u200f' };
                var bits = { b: 1, i: 2, u: 4 };
                var depth = { b: 0, i: 0, u: 0 };
                var text = '';
                var runs = [];
                var add = function (s) {
                    if (!s) return;
                    var flags = (depth.b ? 1 : 0) | (depth.i ? 2 : 0) | (depth.u ? 4 : 0);
                    var run = runs[runs.length - 1];
                    if (run && run[2] === flags && run[1] === text.length) run[1] += s.length;
                    else runs.push([text.length, text.length + s.length, flags]);
                    text += s;
                };
                var re = /<(\/?)([^\s>.\/]*)[^>]*>|&(amp|lt|gt|nbsp|lrm|rlm);/g;
                var from = 0;
                var m;
                while ((m = re.exec(raw)) !== null) {
                    add(raw.substring(from, m.index));
                    from = re.lastIndex;
                    if (m[3]) { add(entities[m[3]]); continue; }
                    var tag = m[2].toLowerCase();
                    if (!bits[tag]) continue;
                    if (m[1]) { if (depth[tag] > 0) depth[tag]--; } else depth[tag]++;
                }
                add(raw.substring(from));
                var spans = runs.filter(function (r) { return r[2] !== 0; })
                    .map(function (r) { return r.join(','); }).join('\u001e');
                var fraction = function (v) { return typeof v === 'number' && isFinite(v) ? String(v / 100) : ''; };
                var anchor = function (v) {
                    if (v === 'start' || v === 'line-left') return 's';
                    if (v === 'end' || v === 'line-right') return 'e';
                    return v === 'center' ? 'm' : '';
                };
                var align = cue.align === 'start' || cue.align === 'left' ? 's'
                    : cue.align === 'end' || cue.align === 'right' ? 'e' : 'm';
                // 'auto' anchors the cue box as its text is aligned, as WebVTT does.
                var positionAnchor = cue.positionAlign && cue.positionAlign !== 'auto' ? anchor(cue.positionAlign) : align;
                var numbered = typeof cue.line === 'number' && cue.snapToLines !== false;
                var line = typeof cue.line !== 'number' || !isFinite(cue.line) ? ''
                    : numbered ? String(cue.line) : String(cue.line / 100);
                return [
                    text,
                    line,
                    numbered ? 'n' : 'f',
                    anchor(cue.lineAlign),
                    fraction(cue.position),
                    positionAnchor,
                    cue.size === 100 ? '' : fraction(cue.size),
                    align,
                    '',
                    spans,
                ].join('\u001f');
            };
            // The active cues of the selected text track, from the TextTrack dash.js made for it.
            player.__nucleusCues = function () {
                var texts = [];
                if (player.getCurrentTextTrackIndex() >= 0) {
                    for (var i = 0; i < video.textTracks.length; i++) {
                        var tt = video.textTracks[i];
                        if (tt.mode === 'disabled') continue;
                        var active = tt.activeCues;
                        if (!active || tt.kind === 'metadata') continue;
                        for (var j = 0; j < active.length; j++) if (active[j].text) texts.push(encodeCue(active[j]));
                    }
                }
                onCues(texts.join('\u0001'));
            };
            [E.STREAM_INITIALIZED, E.QUALITY_CHANGE_RENDERED, E.TRACK_CHANGE_RENDERED, E.TEXT_TRACKS_ADDED]
                .forEach(function (e) { if (e) player.on(e, player.__nucleusTracks); });
            [E.CUE_ENTER, E.CUE_EXIT].forEach(function (e) { if (e) player.on(e, player.__nucleusCues); });
            // Bytes downloaded, for PlaybackStats: every segment dash.js loaded.
            player.__nucleusBytes = 0;
            if (E.FRAGMENT_LOADING_COMPLETED) {
                player.on(E.FRAGMENT_LOADING_COMPLETED, function (e) {
                    var r = e && e.request;
                    if (r) player.__nucleusBytes += r.bytesLoaded || r.bytesTotal || 0;
                });
            }
            ['timeupdate', 'seeked'].forEach(function (e) { video.addEventListener(e, player.__nucleusCues); });
            // Timed metadata: dash.js dispatches an EventStream's events by scheme, so each scheme
            // of the manifest gets a handler, called when playback reaches the event.
            var schemes = {};
            var onEventReached = function (e) {
                var ev = e.event || {};
                var stream = ev.eventStream || {};
                var data = ev.messageData;
                if (data && typeof data !== 'string') { try { data = new TextDecoder().decode(data); } catch (x) { data = ''; } }
                onEvent(String(stream.schemeIdUri || e.type || ''), String(stream.value || ev.value || ''),
                    ev.id == null ? '' : String(ev.id), String(data || ''),
                    Math.round((ev.calculatedPresentationTime || 0) * 1000), Math.round((ev.duration || 0) * 1000));
            };
            player.on(E.MANIFEST_LOADED, function (e) {
                var periods = (e.data && (e.data.Period || e.data.Period_asArray)) || [];
                if (!Array.isArray(periods)) periods = [periods];
                periods.forEach(function (p) {
                    var streams = p.EventStream || p.EventStream_asArray || [];
                    if (!Array.isArray(streams)) streams = [streams];
                    streams.forEach(function (s) {
                        var uri = s.schemeIdUri;
                        if (uri && !schemes[uri]) {
                            schemes[uri] = true;
                            player.on(uri, onEventReached, null, { mode: dashjs.MediaPlayer.events.EVENT_MODE_ON_START || 'eventModeOnStart' });
                        }
                    });
                });
            });
            player.on(E.ERROR, function (e) {
                var code = e && e.error && typeof e.error.code === 'number' ? e.error.code : 0;
                var details = (e && e.error && e.error.message) || String(code);
                // Downloads given up on (manifest 25, content 27, initialization 28): no answer.
                // Parsing failed (10), no streams (32): the source. MSE refused the media (35, append 22).
                var kind = code === 25 || code === 27 || code === 28 ? 2
                    : code === 10 || code === 32 ? 1
                    : code === 35 || code === 22 ? 3 : 4;
                fail(kind, 0, details);
            });
            player.initialize(video, url, false);
            onAttached(player);
        }, function () { onAttached(null); })""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun resetDash(player: JsAny): Unit = js("player.reset()")

private const val BITS_PER_KBIT = 1000.0

@Suppress("UnusedParameter") // read by the JavaScript body
private fun dashBytes(player: JsAny): Double = js("player.__nucleusBytes || 0")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun dashThroughputKbps(player: JsAny): Double =
    js(
        """(function () {
            if (typeof player.getAverageThroughput !== 'function') return 0;
            try {
                var v = player.getAverageThroughput('video');
                if (!(v > 0)) v = player.getAverageThroughput('audio');
                return (v > 0 && isFinite(v)) ? v : 0;
            } catch (e) { return 0; }
        })()""",
    )
