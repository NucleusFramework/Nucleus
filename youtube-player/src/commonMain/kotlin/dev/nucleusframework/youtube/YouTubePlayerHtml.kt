package dev.nucleusframework.youtube

import kotlinx.serialization.json.JsonPrimitive

/** Name of the JS bridge method the player page posts its messages to. */
internal const val PAGE_MESSAGE_METHOD = "nucleusYouTube"

/**
 * The player page: the official IFrame Player API, controls hidden, filling the page.
 *
 * Kotlin → page: `window.nucleusYouTube.<command>` (load, play, pause, stop, seek, volume, mute,
 * rate), sent once the page posted "ready". Page → Kotlin: JSON messages through the webview's
 * JS bridge, `{type: ready | state | progress | rate | error, …}`. They queue until the bridge
 * exists: Android and iOS install it only after the page loaded, and the player may already talk.
 */
internal fun youTubePlayerHtml(options: YouTubePlayerOptions): String {
    val page =
        """
        <!DOCTYPE html>
        <html>
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no">
        <style>
        html, body { margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden; background: #000; }
        #player, iframe { position: absolute; top: 0; left: 0; width: 100%; height: 100%; border: 0; }
        #player { visibility: hidden; }
        </style>
        </head>
        <body>
        <div id="player"></div>
        """.trimIndent()
    return "$page\n<script>\n${playerScript(options)}\n</script>\n</body>\n</html>\n"
}

/** The IFrame API's `playerVars`, as the body of a JS object literal. */
private fun playerVars(options: YouTubePlayerOptions): String =
    buildList {
        add("controls: 0")
        add("disablekb: 1")
        add("fs: 0")
        add("iv_load_policy: 3")
        add("playsinline: 1")
        add("rel: 0")
        add("enablejsapi: 1")
        add("origin: window.location.origin")
        options.interfaceLanguage?.let { add("hl: ${JsonPrimitive(it)}") }
        options.captionsLanguage?.let {
            add("cc_load_policy: 1")
            add("cc_lang_pref: ${JsonPrimitive(it)}")
        }
    }.joinToString(", ")

/**
 * Creates the player and `window.nucleusYouTube`, and posts the player's events to Kotlin: one
 * function scope, opened by [pageHelpersScript] and closed by [playerSetupScript].
 */
private fun playerScript(options: YouTubePlayerOptions): String =
    listOf(pageHelpersScript(), commandsScript(), playerSetupScript(options)).joinToString("\n")

/** The page's state and the message queue to Kotlin. */
private fun pageHelpersScript(): String =
    """
    (function () {
        var queue = [];
        var player = null;
        var ready = false;
        var ticker = null;
        var videoId = null;
        // A cueVideoById in progress drops a playVideo() or a seekTo() made meanwhile: they
        // wait for the cue to end (or 5 s, should that never come).
        var cueing = 0;  // when the cue in progress started, 0 when none
        var playOnCue = false;
        var seekOnCue = -1;
        // A pauseVideo() made while the player buffers (a play just asked, a seek) is dropped:
        // a player that starts or keeps going right after one is paused again.
        var pausedAt = 0;
        // unMute() brings back the volume from before mute(), not one set while muted.
        var volume = 100;
        function isCueing() { return cueing && Date.now() - cueing < 5000; }
        function cue(start) {
            cueing = Date.now();
            player.cueVideoById({ videoId: videoId, startSeconds: start });
        }
        // The cue ended: apply what waited for it.
        function cued() {
            cueing = 0;
            var seek = seekOnCue;
            var play = playOnCue;
            seekOnCue = -1;
            playOnCue = false;
            if (play) pausedAt = 0;
            if (seek >= 0 && play) player.loadVideoById({ videoId: videoId, startSeconds: seek });
            else if (seek >= 0) cue(seek);
            else if (play) player.playVideo();
        }
        function flush() {
            var bridge = window.kmpJsBridge;
            if (!bridge || !bridge.callNative) return;
            while (queue.length) bridge.callNative('$PAGE_MESSAGE_METHOD', queue.shift());
        }
        setInterval(function () { if (queue.length) flush(); }, 100);
        function post(type, data) {
            var message = data || {};
            message.type = type;
            queue.push(JSON.stringify(message));
            flush();
        }
        function progress() {
            if (!ready) return;
            post('progress', {
                t: player.getCurrentTime() || 0,
                d: player.getDuration() || 0,
                b: player.getVideoLoadedFraction() || 0
            });
        }
        // The page stays black until the player is up: no blank frame while it loads.
        function show() {
            var frame = document.getElementById('player');
            if (frame) frame.style.visibility = 'visible';
        }
        function track(state) {
            var moving = state === 1 || state === 3;
            if (moving && !ticker) ticker = setInterval(progress, 250);
            if (!moving && ticker) { clearInterval(ticker); ticker = null; }
        }
    """.trimIndent()

/** `window.nucleusYouTube`, what [YouTubePlayerState] calls. */
private fun commandsScript(): String =
    """
    window.nucleusYouTube = {
        load: function (id, start, autoplay) {
            videoId = id;
            playOnCue = false;
            seekOnCue = -1;
            cueing = 0;
            pausedAt = 0;
            if (autoplay) player.loadVideoById({ videoId: id, startSeconds: start }); else cue(start);
        },
        play: function () {
            pausedAt = 0;
            if (isCueing()) playOnCue = true; else player.playVideo();
        },
        pause: function () { playOnCue = false; pausedAt = Date.now(); player.pauseVideo(); },
        stop: function () { playOnCue = false; seekOnCue = -1; player.stopVideo(); progress(); },
        seek: function (seconds) {
            // A cued video starts playing on seekTo(): it is cued again at the new position.
            var parked = isCueing() || player.getPlayerState() === 5;
            if (isCueing()) seekOnCue = seconds;
            else if (parked) cue(seconds);
            else player.seekTo(seconds, true);
            // getCurrentTime() still answers the old position for a moment, and nothing
            // ticks while paused: report the target, then what the player settled on.
            post('progress', {
                t: seconds,
                d: player.getDuration() || 0,
                b: player.getVideoLoadedFraction() || 0
            });
            if (!parked) setTimeout(progress, 600);
        },
        volume: function (value) { volume = value; player.setVolume(value); },
        mute: function (muted) {
            if (muted) { player.mute(); return; }
            player.unMute();
            player.setVolume(volume);
        },
        rate: function (rate) { player.setPlaybackRate(rate); },
        // What the player itself reports, as JSON: the oracle of the torture suite.
        snapshot: function () {
            if (!ready) return JSON.stringify({ ready: false });
            var url = player.getVideoUrl() || '';
            var id = url.match(/[?&]v=([^&#]+)/);
            return JSON.stringify({
                ready: true,
                s: player.getPlayerState(),
                t: player.getCurrentTime() || 0,
                d: player.getDuration() || 0,
                v: player.getVolume(),
                m: player.isMuted(),
                r: player.getPlaybackRate(),
                id: id ? id[1] : null
            });
        }
    };
    """.trimIndent()

/** Loads the IFrame API and creates the player once it is there. */
private fun playerSetupScript(options: YouTubePlayerOptions): String {
    val host = if (options.privacyEnhanced) "https://www.youtube-nocookie.com" else "https://www.youtube.com"
    return """
        window.onYouTubeIframeAPIReady = function () {
            player = new YT.Player('player', {
                width: '100%',
                height: '100%',
                host: '$host',
                playerVars: { ${playerVars(options)} },
                events: {
                    onReady: function () { ready = true; show(); post('ready'); },
                    onStateChange: function (event) {
                        post('state', { s: event.data });
                        track(event.data);
                        progress();
                        if (cueing && event.data !== -1) cued();
                        var moving = event.data === 1 || event.data === 3;
                        if (moving && pausedAt && Date.now() - pausedAt < 1500) player.pauseVideo();
                    },
                    onPlaybackRateChange: function (event) { post('rate', { r: event.data }); },
                    onError: function (event) {
                        cueing = 0;
                        playOnCue = false;
                        seekOnCue = -1;
                        show();
                        post('error', { c: event.data });
                    }
                }
            });
        };
        var api = document.createElement('script');
        api.src = 'https://www.youtube.com/iframe_api';
        api.onerror = function () { post('error', { c: -1 }); };
        document.head.appendChild(api);
        })();
        """.trimIndent()
}

/**
 * `https://<appIdentifier>`: [appIdentifier] made a valid host name (lower case; anything but
 * letters, digits, dots and dashes becomes a dash).
 */
internal fun originOf(appIdentifier: String): String {
    val host =
        appIdentifier
            .lowercase()
            .replace(Regex("[^a-z0-9.-]"), "-")
            .trim('.', '-')
            .ifEmpty { "nucleus-app" }
    return "https://$host"
}
