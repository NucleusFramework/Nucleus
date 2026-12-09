@file:OptIn(ExperimentalWasmJsInterop::class)
@file:Suppress(
    "UnusedParameter", // parameters are read by the JavaScript bodies
    "TooManyFunctions", // one thin function per MSE call
)

package dev.nucleusframework.mediaplayer.web

import org.w3c.dom.HTMLVideoElement
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

// The MediaSource side of DemuxedMsePlayer. Bytes cross between Kotlin and JavaScript as latin-1
// strings (one char per byte), the one form both the JS and the Wasm targets pass cheaply.

/** Whether the browser has MSE (`MediaSource`, or Safari's `ManagedMediaSource`). */
internal fun mseAvailable(): Boolean = js("!!(window.MediaSource || window.ManagedMediaSource)")

/** Whether MSE plays [mime] (`video/mp4; codecs="…"`). */
internal fun mseSupports(mime: String): Boolean =
    js(
        """(function () {
            var M = window.MediaSource || window.ManagedMediaSource;
            return !!M && M.isTypeSupported(mime);
        })()""",
    )

/** Whether the element plays [mime] by itself ("maybe" / "probably"). */
internal fun canPlayNatively(mime: String): Boolean = js("document.createElement('video').canPlayType(mime) !== ''")

/**
 * A MediaSource attached to [video]; [onOpen] runs once it opens. The handle is passed to the
 * other functions.
 */
internal fun mseCreate(
    video: HTMLVideoElement,
    onOpen: () -> Unit,
): JsAny =
    js(
        """(function () {
            var managed = !window.MediaSource && !!window.ManagedMediaSource;
            var M = window.MediaSource || window.ManagedMediaSource;
            var ms = new M();
            var h = { ms: ms, video: video, buffers: {}, url: null, closed: false };
            ms.addEventListener('sourceopen', function () { if (!h.closed) onOpen(); }, { once: true });
            if (managed) {
                // ManagedMediaSource only streams with remote playback off (AirPlay has its own path).
                video.disableRemotePlayback = true;
                video.srcObject = ms;
            } else {
                h.url = URL.createObjectURL(ms);
                video.src = h.url;
            }
            return h;
        })()""",
    )

/** Adds the SourceBuffer [key] of type [mime]; false when the browser refuses it. */
internal fun mseAddBuffer(
    handle: JsAny,
    key: String,
    mime: String,
): Boolean =
    js(
        """(function () {
            try {
                var sb = handle.ms.addSourceBuffer(mime);
                handle.buffers[key] = { sb: sb, mime: mime };
                return true;
            } catch (e) { return false; }
        })()""",
    )

/** Switches buffer [key] to [mime] (`changeType`); false when the browser cannot. */
internal fun mseChangeType(
    handle: JsAny,
    key: String,
    mime: String,
): Boolean =
    js(
        """(function () {
            var b = handle.buffers[key];
            if (!b) return false;
            if (b.mime === mime) return true;
            if (typeof b.sb.changeType !== 'function') return false;
            try { b.sb.changeType(mime); b.mime = mime; return true; } catch (e) { return false; }
        })()""",
    )

/**
 * Appends [bytes] (latin-1) to buffer [key]; [done] gets "" once appended, "quota" when the
 * buffer is full, or another error.
 */
internal fun mseAppend(
    handle: JsAny,
    key: String,
    bytes: String,
    done: (String) -> Unit,
): Unit =
    js(
        """(function () {
            var b = handle.buffers[key];
            if (!b || handle.closed) { done('closed'); return; }
            var n = bytes.length, data = new Uint8Array(n);
            for (var i = 0; i < n; i++) data[i] = bytes.charCodeAt(i);
            var sb = b.sb;
            function finish(result) {
                sb.removeEventListener('updateend', ok);
                sb.removeEventListener('error', failed);
                done(result);
            }
            function ok() { finish(''); }
            function failed() { finish('error'); }
            sb.addEventListener('updateend', ok);
            sb.addEventListener('error', failed);
            try {
                if (handle.ms.readyState === 'ended') { /* appending reopens it */ }
                sb.appendBuffer(data);
            } catch (e) {
                sb.removeEventListener('updateend', ok);
                sb.removeEventListener('error', failed);
                done(e && e.name === 'QuotaExceededError' ? 'quota' : String(e && e.name || e));
            }
        })()""",
    )

/** Removes [start, end) seconds from buffer [key]; [done] runs once removed (or at once if idle and empty). */
internal fun mseRemove(
    handle: JsAny,
    key: String,
    start: Double,
    end: Double,
    done: () -> Unit,
): Unit =
    js(
        """(function () {
            var b = handle.buffers[key];
            if (!b || handle.closed || end <= start) { done(); return; }
            var sb = b.sb;
            function ok() { sb.removeEventListener('updateend', ok); done(); }
            try {
                sb.addEventListener('updateend', ok);
                sb.remove(start, end);
            } catch (e) { sb.removeEventListener('updateend', ok); done(); }
        })()""",
    )

/** Aborts what buffer [key] is appending (before a seek clears it). */
internal fun mseAbort(
    handle: JsAny,
    key: String,
): Unit =
    js(
        """(function () {
            var b = handle.buffers[key];
            if (b && !handle.closed && handle.ms.readyState === 'open') { try { b.sb.abort(); } catch (e) {} }
        })()""",
    )

/** The end of buffer [key]'s range holding [time] seconds, or -1 when [time] is not buffered. */
internal fun mseBufferedEnd(
    handle: JsAny,
    key: String,
    time: Double,
): Double =
    js(
        """(function () {
            var b = handle.buffers[key];
            if (!b || handle.closed) return -1;
            var r = b.sb.buffered;
            for (var i = 0; i < r.length; i++) {
                if (time >= r.start(i) - 0.1 && time <= r.end(i)) return r.end(i);
            }
            return -1;
        })()""",
    )

/** The start of buffer [key]'s first range, or -1 when empty. */
internal fun mseBufferedStart(
    handle: JsAny,
    key: String,
): Double =
    js(
        """(function () {
            var b = handle.buffers[key];
            if (!b || handle.closed || !b.sb.buffered.length) return -1;
            return b.sb.buffered.start(0);
        })()""",
    )

/** Sets the media's duration in seconds. */
internal fun mseSetDuration(
    handle: JsAny,
    seconds: Double,
): Unit =
    js(
        """(function () {
            if (handle.closed || handle.ms.readyState !== 'open') return;
            for (var k in handle.buffers) if (handle.buffers[k].sb.updating) return;
            try { handle.ms.duration = seconds; } catch (e) {}
        })()""",
    )

/** Marks the end of the media (the element then ends there). */
internal fun mseEndOfStream(handle: JsAny): Unit =
    js(
        """(function () {
            if (handle.closed || handle.ms.readyState !== 'open') return;
            for (var k in handle.buffers) if (handle.buffers[k].sb.updating) return;
            try { handle.ms.endOfStream(); } catch (e) {}
        })()""",
    )

/** Detaches the MediaSource from its element. */
internal fun mseRelease(handle: JsAny): Unit =
    js(
        """(function () {
            if (handle.closed) return;
            handle.closed = true;
            var v = handle.video;
            if (handle.url) {
                URL.revokeObjectURL(handle.url);
                v.removeAttribute('src');
            } else {
                v.srcObject = null;
            }
            v.load();
        })()""",
    )

/**
 * Fetches bytes [start, end] of [url] with [headers] (one "name<TAB>value" per line); [done] gets
 * the body (latin-1), the HTTP status (0: no answer) and the resource's whole length (-1 unknown).
 * A server ignoring the range answers 200 with the whole body.
 */
internal fun fetchRange(
    url: String,
    headers: String,
    start: Double,
    end: Double,
    done: (String?, Int, Double) -> Unit,
): Unit =
    js(
        """(function () {
            var h = {};
            headers.split('\n').forEach(function (line) {
                var i = line.indexOf('\t');
                if (i > 0) h[line.substring(0, i)] = line.substring(i + 1);
            });
            h['Range'] = 'bytes=' + start + '-' + end;
            fetch(url, { headers: h }).then(function (r) {
                if (!r.ok) { done(null, r.status, -1); return; }
                var total = -1;
                var cr = r.headers.get('Content-Range');
                if (r.status === 206 && cr) {
                    var slash = cr.lastIndexOf('/');
                    var t = slash >= 0 ? Number(cr.substring(slash + 1)) : NaN;
                    if (!isNaN(t)) total = t;
                }
                return r.arrayBuffer().then(function (buf) {
                    var a = new Uint8Array(buf), parts = [], step = 8192;
                    for (var i = 0; i < a.length; i += step) {
                        parts.push(String.fromCharCode.apply(null, a.subarray(i, Math.min(i + step, a.length))));
                    }
                    if (r.status !== 206) total = a.length;
                    done(parts.join(''), r.status, total);
                });
            }).catch(function () { done(null, 0, -1); });
        })()""",
    )

/** Reads [video]'s current time, in seconds. */
internal fun currentTimeOf(video: HTMLVideoElement): Double = js("video.currentTime")
