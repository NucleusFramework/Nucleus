@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.mediaplayer.session

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.js

/** Web: the browser's `navigator.mediaSession` (media keys, the browser's and the OS's controls). */
public actual fun platformMediaSession(): PlatformMediaSession = WebMediaSession()

internal class WebMediaSession : PlatformMediaSession {
    override fun update(state: SessionState) {
        showSession(
            state.title.orEmpty(),
            state.artist.orEmpty(),
            state.artworkUri.orEmpty(),
            state.playing,
            state.positionMs.toDouble() / MILLIS,
            state.durationMs.toDouble() / MILLIS,
        )
    }

    override fun start(onCommand: (SessionCommand) -> Unit) {
        listenSession { action, value ->
            when (action) {
                "play" -> onCommand(SessionCommand.Play)
                "pause" -> onCommand(SessionCommand.Pause)
                "stop" -> onCommand(SessionCommand.Stop)
                "nexttrack" -> onCommand(SessionCommand.Next)
                "previoustrack" -> onCommand(SessionCommand.Previous)
                "seekto" -> onCommand(SessionCommand.SeekTo((value * MILLIS).toLong()))
                "seekforward" ->
                    onCommand(
                        SessionCommand.SeekBy(
                            (
                                (
                                    if (value >
                                        0
                                    ) {
                                        value
                                    } else {
                                        SKIP_S
                                    }
                                ) * MILLIS
                            ).toLong(),
                        ),
                    )
                "seekbackward" ->
                    onCommand(
                        SessionCommand.SeekBy(
                            -(
                                (
                                    if (value >
                                        0
                                    ) {
                                        value
                                    } else {
                                        SKIP_S
                                    }
                                ) * MILLIS
                            ).toLong(),
                        ),
                    )
            }
        }
    }

    override fun release() = clearSession()
}

private const val MILLIS = 1000.0
private const val SKIP_S = 10.0

@Suppress("UnusedParameter", "LongParameterList") // read by the JavaScript body
private fun showSession(
    title: String,
    artist: String,
    artwork: String,
    playing: Boolean,
    position: Double,
    duration: Double,
): Unit =
    js(
        """(function () {
            if (!navigator.mediaSession) return;
            var m = navigator.mediaSession.metadata;
            if (!m || m.title !== title || m.artist !== artist) {
                navigator.mediaSession.metadata = new MediaMetadata({
                    title: title, artist: artist, artwork: artwork ? [{ src: artwork }] : [],
                });
            }
            navigator.mediaSession.playbackState = playing ? 'playing' : 'paused';
            if (duration > 0 && navigator.mediaSession.setPositionState) {
                navigator.mediaSession.setPositionState({ duration: duration, position: Math.min(position, duration), playbackRate: 1 });
            }
        })()""",
    )

// The handlers are also kept in globalThis.__nucleusMediaSession, so a test (the conformance
// runner) can act as the browser's controls would.
@Suppress("UnusedParameter") // read by the JavaScript body
private fun listenSession(onAction: (String, Double) -> Unit): Unit =
    js(
        """(function () {
            var actions = ['play', 'pause', 'stop', 'nexttrack', 'previoustrack', 'seekto', 'seekforward', 'seekbackward'];
            var handlers = {};
            actions.forEach(function (a) {
                handlers[a] = function (d) {
                    var v = d && (a === 'seekto' ? d.seekTime : d.seekOffset);
                    onAction(a, typeof v === 'number' ? v : 0);
                };
                if (navigator.mediaSession) {
                    try { navigator.mediaSession.setActionHandler(a, handlers[a]); } catch (e) {}
                }
            });
            globalThis.__nucleusMediaSession = handlers;
        })()""",
    )

private fun clearSession(): Unit =
    js(
        """(function () {
            globalThis.__nucleusMediaSession = undefined;
            if (!navigator.mediaSession) return;
            ['play', 'pause', 'stop', 'nexttrack', 'previoustrack', 'seekto', 'seekforward', 'seekbackward']
                .forEach(function (a) { try { navigator.mediaSession.setActionHandler(a, null); } catch (e) {} });
            navigator.mediaSession.metadata = null;
            navigator.mediaSession.playbackState = 'none';
        })()""",
    )
