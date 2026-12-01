@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.mediaplayer.web

import org.w3c.dom.HTMLVideoElement
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

/**
 * Routes [element] through a WebAudio graph: its source, the equalizer's peaking filters (rebuilt
 * by [setGraphEffects]), a gain and an analyser before the speakers. Null without WebAudio.
 */
@Suppress("UnusedParameter") // read by the JavaScript body
internal fun createAudioGraph(element: HTMLVideoElement): JsAny? =
    js(
        """(function () {
            var Ctx = window.AudioContext || window.webkitAudioContext;
            if (!Ctx) return null;
            var ctx = new Ctx();
            var g = { ctx: ctx, source: ctx.createMediaElementSource(element), filters: [], gain: ctx.createGain(), analyser: ctx.createAnalyser() };
            g.analyser.fftSize = 2048;
            g.source.connect(g.gain);
            g.gain.connect(g.analyser);
            g.analyser.connect(ctx.destination);
            // Created outside a user gesture, the context starts suspended: playing resumes it.
            element.addEventListener('play', function () { if (ctx.state !== 'running') ctx.resume(); });
            if (!element.paused) ctx.resume();
            return g;
        })()""",
    )

/** Sets [graph]'s gain to [gainDb] and its filters to [bands] ("hz,dB" separated by ';'). */
@Suppress("UnusedParameter") // read by the JavaScript body
internal fun setGraphEffects(
    graph: JsAny,
    gainDb: Double,
    bands: String,
): Unit =
    js(
        """(function () {
            var g = graph;
            g.source.disconnect();
            g.filters.forEach(function (f) { f.disconnect(); });
            g.filters = [];
            var node = g.source;
            bands.split(';').forEach(function (b) {
                if (!b) return;
                var p = b.split(',');
                var f = g.ctx.createBiquadFilter();
                f.type = 'peaking';
                f.frequency.value = Number(p[0]);
                f.Q.value = 1.41; // about an octave
                f.gain.value = Number(p[1]);
                node.connect(f);
                node = f;
                g.filters.push(f);
            });
            node.connect(g.gain);
            g.gain.gain.value = Math.pow(10, gainDb / 20);
        })()""",
    )

/** The RMS level of [graph]'s output now, in dBFS (-100 for silence). */
@Suppress("UnusedParameter") // read by the JavaScript body
internal fun graphLevelDb(graph: JsAny): Double =
    js(
        """(function () {
            var a = graph.analyser, data = new Float32Array(a.fftSize);
            a.getFloatTimeDomainData(data);
            var sum = 0;
            for (var i = 0; i < data.length; i++) sum += data[i] * data[i];
            var rms = Math.sqrt(sum / data.length);
            return rms > 0 ? Math.max(-100, 20 * Math.log10(rms)) : -100;
        })()""",
    )
