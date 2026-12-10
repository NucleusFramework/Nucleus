@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.mediaplayer.hls

import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.ID3_SCHEME
import dev.nucleusframework.mediaplayer.TimedMetadata
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.subtitle.StyledCueCodec
import dev.nucleusframework.mediaplayer.web.WebStream
import dev.nucleusframework.mediaplayer.web.WebStreamEvents
import dev.nucleusframework.mediaplayer.web.WebStreamingPlayer
import dev.nucleusframework.mediaplayer.web.decodeStreamTracks
import org.w3c.dom.HTMLVideoElement
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

/**
 * HLS through hls.js over MSE, the same in every browser that has MSE (Chrome's own HLS has no
 * usable live support, Firefox has none); the element plays it natively where there is no MSE.
 * hls.js is imported on the first HLS stream.
 */
internal object HlsJsPlayer : WebStreamingPlayer {
    override val format: AdaptiveFormat = AdaptiveFormat.HLS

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
            onTracks = { encoded -> if (!released) events.onTracks(decodeStreamTracks(encoded)) },
            onCues = { encoded -> if (!released) events.onStyledCues(StyledCueCodec.decode(encoded)) },
            onId3 = { frameId, description, data, timeMs ->
                if (!released) {
                    events.onTimedMetadata(TimedMetadata(ID3_SCHEME, frameId, description, data, timeMs.toLong(), 0L))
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

    override val bytesReceived: Long get() = hls?.let { hlsBytes(it).toLong() } ?: 0L

    // hls.js's own bandwidth estimate (EWMA of its fragment loads), 0 before the first.
    override val downloadBitsPerSecond: Long get() = hls?.let { hlsBandwidth(it).toLong() } ?: 0L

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
@Suppress("UnusedParameter", "LongParameterList", "LongMethod") // read by the JavaScript body, which is long
private fun loadHls(
    video: HTMLVideoElement,
    url: String,
    headers: String,
    onAttached: (JsAny?) -> Unit,
    onTracks: (String) -> Unit,
    onCues: (String) -> Unit,
    onId3: (String, String, String, Double) -> Unit,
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
            // The active cues of the selected subtitle track, from the TextTrack hls.js made for it.
            hls.__nucleusCues = function () {
                var texts = [];
                if (hls.subtitleTrack >= 0) {
                    for (var i = 0; i < video.textTracks.length; i++) {
                        var tt = video.textTracks[i];
                        if (tt.mode === 'disabled') tt.mode = 'hidden';
                        var active = tt.activeCues;
                        if (!active || tt.kind === 'metadata') continue;
                        for (var j = 0; j < active.length; j++) if (active[j].text) texts.push(encodeCue(active[j]));
                    }
                }
                onCues(texts.join('\u0001'));
            };
            [Hls.Events.MANIFEST_PARSED, Hls.Events.LEVEL_SWITCHED, Hls.Events.AUDIO_TRACK_SWITCHED,
             Hls.Events.SUBTITLE_TRACK_SWITCH, Hls.Events.AUDIO_TRACKS_UPDATED, Hls.Events.SUBTITLE_TRACKS_UPDATED]
                .forEach(function (e) { hls.on(e, hls.__nucleusTracks); });
            hls.on(Hls.Events.SUBTITLE_FRAG_PROCESSED, hls.__nucleusCues);
            // Bytes downloaded, for PlaybackStats: playlists and fragments (or parts), as loaded.
            hls.__nucleusBytes = 0;
            [Hls.Events.MANIFEST_LOADED, Hls.Events.LEVEL_LOADED, Hls.Events.AUDIO_TRACK_LOADED,
             Hls.Events.SUBTITLE_TRACK_LOADED].forEach(function (e) {
                hls.on(e, function (event, data) { if (data && data.stats) hls.__nucleusBytes += data.stats.loaded || 0; });
            });
            hls.on(Hls.Events.FRAG_LOADED, function (event, data) {
                var loaded = data && (data.part || data.frag);
                if (loaded && loaded.stats) hls.__nucleusBytes += loaded.stats.loaded || 0;
            });
            ['timeupdate', 'seeked'].forEach(function (e) { video.addEventListener(e, hls.__nucleusCues); });
            // Timed ID3: the samples hls.js extracts (FRAG_PARSING_METADATA: an emsg-wrapped or
            // in-band ID3 tag and its time), decoded here (text frames, TXXX with its description).
            // Its metadata TextTrack is not used: an element outside the page keeps activeCues
            // empty and fires no cuechange. A sample is the event when playback crosses its time
            // between two time updates; a seek starts over from where it lands, as ExoPlayer does.
            var id3Samples = [];
            var lastTime = 0;
            var syncsafe = function (b, i) { return (b[i] << 21) | (b[i + 1] << 14) | (b[i + 2] << 7) | b[i + 3]; };
            var decodeText = function (bytes, encoding) {
                var label = encoding === 1 ? 'utf-16' : encoding === 2 ? 'utf-16be' : encoding === 3 ? 'utf-8' : 'latin1';
                try { return new TextDecoder(label).decode(bytes); } catch (x) { return ''; }
            };
            var id3Frames = function (b) {
                var frames = [];
                if (!b || b.length < 10 || b[0] !== 0x49 || b[1] !== 0x44 || b[2] !== 0x33) return frames;
                var version = b[3];
                var end = Math.min(b.length, 10 + syncsafe(b, 6));
                for (var i = 10; i + 10 <= end;) {
                    var id = String.fromCharCode(b[i], b[i + 1], b[i + 2], b[i + 3]);
                    var size = version >= 4 ? syncsafe(b, i + 4) : ((b[i + 4] << 24) | (b[i + 5] << 16) | (b[i + 6] << 8) | b[i + 7]);
                    if (!size || id.charCodeAt(0) === 0) break;
                    var body = b.subarray(i + 10, Math.min(end, i + 10 + size));
                    if (id[0] === 'T' && body.length) {
                        var text = decodeText(body.subarray(1), body[0]).replace(/\0+$/, '');
                        var info = '';
                        if (id === 'TXXX') {
                            var cut = text.indexOf('\0');
                            info = cut < 0 ? '' : text.substring(0, cut);
                            text = cut < 0 ? text : text.substring(cut + 1);
                        }
                        frames.push([id, info, text]);
                    }
                    i += 10 + size;
                }
                return frames;
            };
            hls.on(Hls.Events.FRAG_PARSING_METADATA, function (event, data) {
                (data.samples || []).forEach(function (sample) {
                    var time = typeof sample.pts === 'number' ? sample.pts : sample.dts;
                    if (typeof time !== 'number') return;
                    id3Frames(sample.data).forEach(function (f) { id3Samples.push({ time: time, frame: f }); });
                });
                id3Samples.sort(function (x, y) { return x.time - y.time; });
            });
            video.addEventListener('seeked', function () { lastTime = video.currentTime; });
            video.addEventListener('timeupdate', function () {
                var now = video.currentTime;
                if (now > lastTime) {
                    id3Samples.forEach(function (s) {
                        if (s.time > lastTime && s.time <= now) onId3(s.frame[0], s.frame[1], s.frame[2], Math.round(s.time * 1000));
                    });
                }
                lastTime = now;
            });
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

@Suppress("UnusedParameter") // read by the JavaScript body
private fun hlsBytes(hls: JsAny): Double = js("hls.__nucleusBytes || 0")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun hlsBandwidth(
    hls: JsAny,
): Double = js("(hls.bandwidthEstimate > 0 && isFinite(hls.bandwidthEstimate)) ? hls.bandwidthEstimate : 0")
