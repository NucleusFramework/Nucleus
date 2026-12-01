# media-player internals

Imported from kdroidFilter/ComposeMediaPlayer (`master` at 5e3b90f, MIT, same author), then rebuilt so that every platform behaves the same and the desktop never copies a frame on the CPU. Three **Kotlin Multiplatform** modules (jvm, android, iOS, js, wasmJs), one package `dev.nucleusframework.mediaplayer` (`.audio` for the audio player):

| Module | Artifact | Holds |
|---|---|---|
| `media-engine` | `nucleus.media-engine` | `MediaPlaybackState` (the contract below, no UI), the engine SPI, every platform engine, the desktop natives (`nucleus_mediaplayer`), `PlayerContractTest` |
| `media-player` | `nucleus.media-player` | `VideoPlayerState` / `DefaultVideoPlayerState`, `VideoPlayerSurface`, fullscreen, subtitles, picture-in-picture |
| `media-hls` | `nucleus.media-hls` | HLS, kept out of the engine (Media3's pattern): `media3-exoplayer-hls` on Android, hls.js on the web; nothing on the desktop and iOS, whose OS plays HLS |
| `media-session` | `nucleus.media-session` | The system's media session of a player (`MediaSessionBinding`, `MediaSessionEffect`): Media3 `MediaSession` + `NucleusPlaybackService` (notification, background playback) on Android, `navigator.mediaSession` on the web, `media-control` (SMTC / Now Playing / MPRIS) on the desktop, `MPNowPlayingInfoCenter` on iOS |
| `audio-player` | `nucleus.audio-player` | `AudioPlayer` and `rememberAudioPlayerLiveState`, on the platform decoders through the same `MediaPlaybackState` |

`media-engine` has no UI dependency (Compose runtime only, for snapshot state): on the desktop it does not depend on window-runtime. A desktop session hands its texture to a `DesktopVideoSink` (`@InternalMediaPlayerApi`) made per session by the factory `media-player` passes to `createDesktopPlaybackState`; `media-player`'s sink turns it into a `TextureView` source synchronously (the IOSurface is retained before the engine may drop it) and signals each frame. The audio player passes none. The engine SPI stays `internal` to `media-engine`; the modules above reach it only through `MediaPlaybackState`, `createMediaPlaybackState` and a few `@InternalMediaPlayerApi` hooks (the video output, the trace, the iOS instrumented factory, the desktop's live-session count).

## Architecture: one player, one engine per platform

`MediaPlaybackState` (`media-engine`, commonMain) **is** the player on every platform: `DefaultVideoPlayerState` adds the aspect ratio, fullscreen and subtitles on top of it, `AudioPlayer` an audio-shaped facade. It holds all the behaviour; a platform only supplies a `PlaybackEngine` that opens `PlaybackSession`s (`engine/PlaybackSession.kt`): a narrow command set (`play`, `pause`, `seekTo(ms)`, `setVolume`, `setRate`, `positionMs`, `release`) and raw events (`onReady(MediaInfo)`, `onBuffering`, `onSeekCompleted`, `onEnded`, `onPausedByEngine`, `onVideoSize`, `onError(kind)`). An engine keeps no player state of its own, clamps nothing and decides no policy (looping, end of media, what a stop is).

| Platform | Engine | Video output |
|---|---|---|
| Windows | `IMFMediaEngine` in frame-server mode (`mediaplayer_windows.cpp`) | `TransferVideoFrame` into a shared keyed-mutex RGBA D3D11 texture, composited by window-runtime's `TextureView` (ANGLE import): **no CPU copy** |
| macOS | `AVPlayer` + `AVPlayerItemVideoOutput`, one per session, on its own serial queue (`nucleus_mediaplayer_macos.m`) | each frame drawn by Metal (rotation applied) into one IOSurface per session, composited by `TextureView`: **no CPU copy** |
| Linux | GStreamer (to port) | DMA-BUF through `TextureView` |
| Android | Media3 `ExoPlayer`, one per session, on the main looper | `PlayerView` (TextureView or SurfaceView) |
| iOS | `AVPlayer`, one per session, main queue | `AVPlayerLayer` |
| Web (js, wasmJs) | an HTML `<video>` per session, never in the page | each frame copied into a WebGL texture shared with Compose (`rememberWebGLRenderTarget`, Compose 1.13) and drawn by Compose: **no CPU copy** |

Subtitles and the overlay are laid out once (`VideoSurfaceLayout`); only the video itself is platform code. Android and iOS add picture-in-picture on top (`AndroidVideoPlayerState`, `IosVideoPlayerState`).

## Contract

What every player does, whatever the platform. `PlayerContractTest` checks each rule on the common code with a scripted engine (all targets); `PlayerConformance` checks them against each real engine, with real media and the frames on screen. Where a rule says *exactly*, the check has no tolerance beyond a millisecond of float rounding or zero frames.

- **Threads.** Every public call is safe from any thread. It updates what you read at once (`isPlaying` is `true` when `play()` returns with media loaded) and records the intent; a serialized context brings the engine to the intent (*reconcile*: pause, then the latest seek, then play). A storm of calls therefore costs a few engine calls and the last intent wins. Engine events are handled on the same context, in order. `onPlaybackEnded` / `onRestart` run on the main thread when there is one.
- **Trace.** The discrete state (`hasMedia`, `isLoading`, `isPlaying`, `error`) and the end / restart events form a trace, emitted once per settled step of the serialized context, never a half-applied state. For the same scenario every platform produces the same trace (`MediaPlaybackState.traceObserver`, `@InternalMediaPlayerApi`); buffering is left out of it, since it depends on I/O.
- **Open.** `openUri` / `openFile` / `openAsset` set `isLoading = true`, `hasMedia = false`, `isPlaying = false`, position exactly 0, clear `error` and the metadata, and release the previous session before opening the next one. Events of a replaced session are ignored. When ready: `hasMedia = true`, `isLoading = false`, duration and metadata set, volume, rate and loop applied, then playback starts if the open asked for `PLAY` (or `play()` was called meanwhile). A paused open shows frame 0.
- **Position.** `currentTime` / `duration` are seconds, `sliderPos` is `0..1000`. While playing, the position is read from the engine every 100 ms. It is not published while the user drags or while a seek is in flight, so the slider never jumps back. An unbounded stream has `duration = 0` and keeps the slider at 0; seeks are ignored there.
- **Seek.** `seekTo(v)` clamps to `0..1000` (`seekToMillis(ms)` to the duration), moves the slider at once, and shows **the frame whose interval contains the target** (not the next one, not a key frame). The position reads the target exactly, from the call on, and still does once the engine landed (engines land within a frame and say so differently). A seek completing while a newer one waits never moves the slider back. Paused, it stays paused.
- **Pause.** Paused, the position is the start of the frame on screen (`PlaybackSession.displayedFrameMs`): position and picture name the same frame, exactly. It then never moves until `play()`.
- **End.** Without `loop`: the player pauses, `isPlaying = false`, slider at 1000, position exactly the duration, the last frame stays on screen, `onPlaybackEnded` runs once; `play()` afterwards starts over. With `loop`: playback goes on, `onRestart` once per pass, never `onPlaybackEnded`. Engines that can loop gaplessly do it themselves and report each wrap (`loopsNatively`, `onLooped`); the others seek back to 0.
- **Stop.** Pause and rewind to exactly 0; the media stays loaded and frame 0 is shown.
- **Volume and rate.** Clamped (`0..1`, `MIN_PLAYBACK_SPEED..MAX_PLAYBACK_SPEED`), applied on every source, kept across opens.
- **Pauses the player did not ask for** (audio focus, headphones, a call, an autoplay policy) set `isPlaying = false` and stay until `play()`.
- **Buffering** shows as `isLoading` while the media is loaded; it does not pause.
- **Errors.** `SourceError` for a missing, unreadable or unrecognised source and an HTTP error status; `NetworkError` when the connection itself fails; `CodecError` for a recognised container the platform cannot decode; `UnknownError` otherwise. When `error` becomes visible, `hasMedia`, `isLoading` and `isPlaying` are already `false`. An error releases the session; commands do nothing until the next open, which plays normally (a failure never poisons the player). `clearError()` clears it.
- **Metadata.** Sizes are the displayed ones (a track stored landscape with "rotate 90" is portrait). A field the platform cannot report stays `null`; a reported field must be exact (no guessed sample rates).
- **Surfaces.** A `VideoPlayerSurface` recomposed for the same state (a screen left and come back to, a list item recycled) shows the same frame and playback goes on.
- **Dispose.** Idempotent; releases the session after the commands already queued; afterwards nothing runs, no callback fires, every call is a no-op.
- **Playlist.** `setPlaylist(items, startIndex)` (`openUri` is a one-item playlist): at the end of an item the next one starts (`ItemChanged` in the trace, `onItemChanged`), never `onPlaybackEnded`, which only comes at the end of the last item. `repeatMode` (`OFF`, `ONE` = `loop`, `ALL`) and `shuffle` (each item once per pass, the current one first) decide which item is next. `next()` / `skipTo(i)` open the item at once (loading), keeping playing or paused; `previous()` goes to the previous item within the first 3 s and back to the start of the current one after. The next item is prepared 3 s before the end, so the switch is near gapless: in the engine's own session where it can continue into a queued source (ExoPlayer: `queueNext` / `onItemTransition`, Media3's own playlist), in a paused session of its own swapped in at the end elsewhere; either way no loading state in between. A prepared item that fails reports its error when its turn comes; `next()` recovers. A change of resolution between items reconfigures the hardware decoder on every engine: the near-gapless budget applies between items of one format.
- **Tracks.** `tracks` lists the media's audio languages, video variants and subtitle tracks (`MediaTrack`: type, label, language, size, bitrate, `selected`); a video variant is selected when it is the one on screen, chosen or adaptive. `selectTrack` plays that language, locks that variant, shows those subtitles, whose text showing now is `cues` (drawn by `VideoPlayerSurface` in the subtitle style); `clearTrackSelection(type)` goes back to adaptive video, the default audio, no subtitles. Subtitles are off until selected. ExoPlayer (`TrackSelectionOverride`, `onCues`), hls.js (`levels`, `audioTracks`, `subtitleTracks`, the TextTrack it attaches, in `hidden` mode), Media Foundation (`IMFMediaEngineEx` stream selection). **Deviations on Windows**: Media Foundation's HLS source adapts the variants itself and shows one video track; it lists the alternate audio renditions and accepts a selection (S_OK) but keeps the default one; subtitles carried by a stream are not offered (its timed text, `IMFTimedText`, delivered WebVTT cues about one run in two and its notifications destabilised the engine). The `tracks-*` scenarios check each and say `DEVIATION`.
- **Request headers.** `MediaItem.headers` / `openUri(uri, headers)` go with every HTTP request for the source, and for HLS with its playlists and segments. Android: the session's `DefaultHttpDataSource`. Web: hls.js's `xhrSetup` for a stream; a plain file is fetched with them and played from a blob (a `<video>` sends no headers of ours; the whole file is held in memory). Desktop: Media Foundation and AVFoundation take no headers, so the source goes through a loopback proxy in the JVM (`HeaderProxy`) that adds them; relative URLs of a playlist resolve to it, absolute URLs to another host bypass it. iOS: `AVURLAssetHTTPHeaderFieldsKey`. A 4xx without the header is a `SourceError`.
- **System session.** `MediaSessionBinding(playback)` (`media-session`) shows the item playing (its `MediaItem` title, artist, artwork, else the media's title), whether it plays, its position and duration, and next / previous availability, in the system's media controls, and sends their commands back (play, pause, toggle, stop, next, previous, seek to, seek by). On Android the app declares `NucleusPlaybackService` (`foregroundServiceType="mediaPlayback"`) for the notification and background playback. `session-binding` checks the binding through a recording session on every platform; `session-system` drives the real one where a test can: a Media3 `MediaController` on Android, the handlers registered on `navigator.mediaSession` on the web (no probe of SMTC / Now Playing / MPRIS on the desktop: `media-control`'s own tests cover them).
- **HLS.** An `.m3u8` follows every rule above: exact positions, the frame containing a seek target on screen whatever segment it is in, one end, loops, errors (a missing playlist and a missing segment are `SourceError`: an HTTP 4xx is never retried). A playlist with no end (live) is an unbounded stream: duration 0, `isLive`, and its seekable window (DVR) in `seekableStartMs..seekableEndMs`: a seek within it lands exactly (the slider spans the window), clamped to the live edge; without a window, seeks are ignored. **Deviation on Windows**: Media Foundation seeks a live stream to the start of a segment, not to the frame. When the error of a missing segment comes depends on how far the engine buffers ahead (during playback on Android, at open in the browser), not what it is. AVPlayer reports a refused segment only in the item's error log (`AVPlayerItemNewErrorLogEntryNotification`, `errorStatusCode` 4xx or CoreMedia's -12938..-12940) and would retry it: the Apple engines fail the session on it. **Deviation**: on Windows, Media Foundation's HLS source fetches segments with its own HTTP stack and reports nothing when one fails; it plays over the gap to the end (`hls-segment-404` checks exactly that there and says `DEVIATION`).
- **Seek mode.** `seekMode` (`MediaPlaybackState`, `VideoPlayerState`) is `EXACT` (every rule above) or `CLOSEST_SYNC`: a seek shows the key frame closest to the target, without decoding the frames before it (scrubbing), and once it landed the position is that key frame's, exactly; kept across opens. ExoPlayer: `SeekParameters.CLOSEST_SYNC`, its key frame reported with `DISCONTINUITY_REASON_SEEK_ADJUSTMENT`. The web: `HTMLMediaElement.fastSeek` (Firefox, Safari). **Deviations**: Chrome has no `fastSeek`, and Media Foundation's `MF_MEDIA_ENGINE_SEEK_MODE_APPROXIMATE` lands near the target (frame 117 for 4 s on a 3 s GOP), not on a key frame, while reporting the target: both keep seeking exactly (`PlaybackSession.seeksToKeyFrames` false). `seek-closest-sync` / `seek-closest-sync-playing` check it on `long-60s.mp4` (key frames every 3 s).
- **Stats.** `stats` (`MediaPlaybackState`, `VideoPlayerState`) is a snapshot read from the engine at each call: frames shown, frames dropped, and media buffered past the position, since the media opened. ExoPlayer: its frame-metadata listener (frames released to the surface), `onDroppedVideoFrames`, `totalBufferedDuration`. Media Foundation: the frames the render thread transferred, `MF_MEDIA_ENGINE_STATISTIC_FRAMES_DROPPED`, the buffered range holding the position. The web: `getVideoPlaybackQuality()` (Chrome also counts the few frames it decodes ahead at open) and `buffered`. `stats` checks the rate (Windows 61 frames in 2014 ms, A12 60 in 2002 ms, Chrome 60 in 2000 ms, none dropped), that nothing is shown while paused, and that a new open counts from zero.
- **DASH and Smooth Streaming.** An `.mpd` (`media-dash`) and a `<name>.ism/Manifest` (`media-smoothstreaming`) follow the rules of HLS: exact positions, the frame containing a seek target across segments, one end, a missing manifest or segment is a `SourceError`, and a DASH stream's variants, languages and subtitles are tracks. Like `media-hls`, each module is what enables the format (Media3's `media3-exoplayer-dash` / `-smoothstreaming` on Android, found by `DefaultMediaSourceFactory`; dash.js on the web, registered with `WebStreaming` on load, the MSS plugin imported first for Smooth Streaming: dash.js finds it on the global `dashjs` object at `initialize`); dash.js is imported on the first stream only and an HTTP 4xx is final (its response interceptors also see failed requests). Media Foundation plays DASH natively, so the desktop targets carry nothing. ExoPlayer would prefer an audio track in the device's languages (a phone set to Hebrew and French played French): the engine clears `preferredAudioLanguages`, so the stream's default plays, as on every platform; between two audio adaptation sets with no `alternate` role, ExoPlayer takes the last. **Deviations**: no Smooth Streaming in Media Foundation or AVFoundation (an open reports an error at once, `smooth-open-plays` checks it), and no DASH in AVFoundation; Media Foundation plays over a missing DASH segment, as over a missing HLS one. A Smooth Streaming manifest has no frame rate, and ExoPlayer shows the first frame at or after a seek target: on Android a paused seek right after open that falls between two frame starts shows the next frame (`smooth-seek-frame-exact` says `DEVIATION` and checks frame starts).
- **Audio only.** `createMediaPlaybackState(audioOnly = true)` (what `AudioPlayer` uses) plays the sound of any media, a video file included, without decoding its picture: no `videoWidth`, no selected video track, no video decoder held. ExoPlayer: the video track type disabled in its track selection. Media Foundation: an engine created with `MF_MEDIA_ENGINE_AUDIOONLY` (deselecting the video stream once the frame-server engine is running stalls its clock). Web: an `<audio>` element. `audio-only-decoding` checks it on a video file. Not yet applied by the Apple engines (AVPlayer still decodes the picture of a video file opened in `AudioPlayer`).

## Conformance: how the platforms are kept identical

1. A behaviour is a rule above plus a scenario in `examples/media-player-conformance` (`PlayerConformance`), written once in common code against `VideoPlayerState` and a `ConformanceHost` (players shown on screen, the fixtures, a read-back of the displayed pixels, a remount). The `audio-*` scenarios (`AudioConformance.kt`) hold `AudioPlayer` to the same rules, on each format every platform must decode, and run in the same list, so every runner runs them.
2. The fixtures (`media-player/fixtures/`, generated by `fixtures/generator/gen_fixtures.cpp` with Media Foundation and committed) number every frame: 11 bits plus an odd parity block, black and white, in the bottom quarter of the picture (an all-black capture never reads as a frame), above one colour per second. A capture therefore says which frame is on screen. Also: audio only, video only, portrait, a track rotated 90 degrees, WMV, a corrupt file, and one 4 s 440 Hz tone (48 kHz stereo) per audio format: `tone-4s.mp3` (Media Foundation's MP3 encoder), `tone-4s.flac` and `tone-4s.wav` (written by hand: verbatim FLAC subframes, plain RIFF; Media Foundation's FLAC encoder takes no PCM input type), with `audio-only-3s.m4a` for AAC. `build.bat audio` rewrites only those.
3. Each scenario checks, with the same expected values on every platform: the trace (`expectTrace`, exact), the positions (to the millisecond), the frame on screen (to the frame: 0 after a seek, a pause, a stop, at the end), and latencies against budgets (`metric`), which it reports.
4. Each platform has a runner that executes the same list:
   - desktop: `./gradlew :media-player:jvmTest --tests '*MediaPlayerDesktopSuite*' -PmediaE2e=true` (each scenario in its own JVM running a real `nucleusApplication`; the screen read back through `screen-capture`; a loopback HTTP server with ranges for the network scenarios);
   - Android: `examples/media-player-android-conformance` (`PixelCopy` read-back, loopback HTTP server, players mixing audio so another app cannot pause them, results on logcat tag `MediaConformance`): `./gradlew :examples:media-player-android-conformance:installDebug`, then `adb shell am start -n dev.nucleusframework.mediaplayer.androidconformance/.ConformanceActivity [--es scenario <name>]`;
   - web: `./gradlew :media-player:wasmJsBrowserTest -PmediaWebE2e=true [-PmediaScenario=<prefix>]` (Chrome headless through Karma; real `VideoPlayerSurface`s in a `ComposeViewport`, read back from Compose's own canvas, so the frame checked is the one the page shows, where it shows it).
5. A skipped check (no read-back, a field the platform does not report, no composition to remount in) is printed as `SKIP`, never counted as passed.
6. A platform conforms when its runner is green. A new engine or a fix lands with its runner's output.

The desktop runner adds the **torture** (`torture:<name>`): churn with leak counters (handles, GDI, threads, native sessions; measured after a warm-up, since Media Foundation grows its pools on first use), the API from 8 threads at once, seek and open storms, six players in one window each showing its own frame, release from inside callbacks, fullscreen storms, HTTP playback and a stalled HTTP source (release must not wait on the network), every file-URI shape with spaces and non-ASCII names, the JVM exiting with players alive, WMV, a blur over the surface, `ContentScale.Crop` clipping. Replay a seed with `-PmediaSeed=<seed>`, one scenario with `-PmediaScenario=torture:churn`.

### Measured (1 December 2026)

All 28 video scenarios pass on each platform below (the 14 torture scenarios too on Windows and macOS). Windows 11 (desktop, Media Foundation), macOS 27.2 on an Apple M4 (desktop, AVFoundation + Metal), the iOS 26.2 simulator (iPhone 17 Pro; read back from the decoder), Chrome headless 158 on Windows (wasm), Samsung Galaxy A12 SM-A125F (Android 12, Helio P35: an entry-level 2021 phone). Milliseconds unless noted; p90 over the scenario's repetitions.

| Measure | Windows | macOS | iOS simulator | Web | Galaxy A12 | Budget |
|---|---|---|---|---|---|---|
| Open (local file, median) | 138 | 134 | 25 | 21 | 251 | 2 000 |
| First frame after ready | 107 | 158 | 36 | 1 | 553 | 1 000 |
| `play()` to moving, p90 | 111 | 198 | 197 | 116 | 529 | 1 000 |
| `pause()` to still, p90 | 128 | 133 | 126 | 141 | 131 | 400 |
| Paused seek to exact frame on screen, p90 | 49 | 78 | 82 | 25 | 424 | 1 500 |
| Frame on screen vs paused position | 0 frames | 0 frames | 0 frames | 0 frames | 0 frames | 0 |
| Clock drift over 5 s | 1 | 4 | 46 | 0 | 3 | 80 |
| Rate 2x (measured ratio) | 1.993 | 1.999 | 1.999 | 2.000 | 1.997 | ±0.06 |
| Picture still across a loop | 107 | 112 | 135 | 86 | 322 | 500 |
| Position updates per second | 9 | 10 | 10 | 9 | 10 | ≥ 8 |
| Error: missing file | 76 | 37 | 12 | 11 | 44 | 2 000 |
| Error: corrupt file | 107 | 72 | 25 | 10 | 300 | 2 000 |
| Error: HTTP 404 | 155 | 84 | 60 | 10 | 70 | 3 000 |
| Error: connection refused | 16 369 | 98 | 12 | 11 | 3 103 | 25 000 |
| Duration of `colors-6s.mp4` | 6 015 | 6 015 | 6 000 | 6 015 | 6 015 | 6 000..6 050 |

The 11 `audio-*` scenarios (`AudioPlayer`) pass on Windows, the Galaxy A12 and Chrome headless (macOS and iOS: not run yet):

| Measure (audio) | Windows | Web | Galaxy A12 | Budget |
|---|---|---|---|---|
| Open (WAV / MP3 / FLAC / AAC) | 76 / 78 / 109 / 88 | 21 / 80 / 21 / 10 | 110 / 252 / 295 / 210 | 2 000 |
| `play()` to moving (WAV / MP3 / FLAC / AAC) | 73 / 73 / 42 / 55 | 94 / 31 / 98 / 105 | 312 / 470 / 324 / 515 | 1 000 |
| Duration (WAV / MP3 / FLAC / AAC; nominal 4 000 / 4 000 / 4 000 / 3 000) | 4 000 / 4 056 / 4 000 / 3 007 | 4 000 / 4 000 / 4 000 / 3 007 | 4 000 / 4 056 / 4 000 / 3 007 | -50..+100 |
| Position still across a loop | 126 | 117 | 309 | 500 |
| Rate 2x (measured ratio) | 2.004 | 1.999 | 2.007 | ±0.06 |
| Error: missing file / HTTP 404 / refused | 62 / 142 / 16 371 | 11 / 10 / 11 | 69 / 69 / 3 108 | 2 000 / 3 000 / 25 000 |

The 7 `hls-*` scenarios pass on Windows (one `DEVIATION`, see the contract), macOS, the iOS simulator, the Galaxy A12 and Chrome headless (through hls.js):

| Measure (HLS) | Windows | macOS | iOS sim. | Web | Galaxy A12 | Budget |
|---|---|---|---|---|---|---|
| Open (master playlist) | 185 | 240 | 119 | 42 | 382 | 2 000 |
| Paused seek to exact frame, worst of five | 43 | 110 | 153 | 15 | 300 | 1 500 |
| Duration (playlist: 6 000) | 6 005 | 6 005 | 6 000 | 6 005 | 6 000 | 6 000..6 050 |
| Error: missing playlist | 138 | 95 | 22 | 11 | 58 | 3 000 |

The MP3's duration is the one difference: Chrome leaves the encoder's padding out (the file has no LAME gapless header), Media Foundation and ExoPlayer count it. The web reports no sample rate or channel count (no API for it), so those checks are skipped there.

Latency is hardware: the budgets are what the slowest supported device must meet, the numbers above are where each platform stands. Media Foundation retries a refused connection for about 15 s before reporting it.

### ComposeMediaPlayer issues

Checked against the original tracker (Windows, Android, web). "Scenario" means a conformance or torture scenario now fails if it comes back.

| Issue | Problem | Now |
|---|---|---|
| #253 | After a video fails, no video plays anymore | `recover-after-error`, every platform |
| #228 | Web: `currentTime` updated about once a second | `position-cadence` (one update per 100 ms), every platform |
| #137, #203 | State lost when the surface is recomposed | `remount-keeps-playing` (desktop, Android; the web has no composition in its runner) |
| #126 | Loop not smooth | Native gapless loops (Media Foundation, ExoPlayer `REPEAT_MODE_ONE`, `<video loop>`); `loop-restarts` measures the gap |
| #202 | Rotation metadata ignored | `rotated-video`, every platform |
| #254 | WMV does not play | `torture:wmv` (Windows; other platforms do not decode WMV) |
| #151 | `blur()` over the player turns it white | `torture:blur` (desktop: the video is part of the Compose scene through `TextureView`) |
| #49 | Content overflows its surface with `ContentScale` | `torture:content-scale-clip` |
| #249, #159 | Native crash on Windows when a player is disposed | The engine was rewritten (registry ids, render thread joined before shutdown); `churn`, `dispose-from-callback`, `exit-live` |
| #139, #138, #74 | Paused seek not shown, position not reaching the end, paused open | `seek-paused-frame-exact`, `end-stops-once`, `open-paused-shows-first-frame`, to the frame |
| #251 | Web: Esc from fullscreen leaves `isFullscreen` stuck | No browser fullscreen API any more: fullscreen is the common `FullScreenLayout` (a dialog), whose dismissal by Esc (web) or Back (Android), like Esc on the desktop, sets `isFullscreen = false`: no second state to fall out of sync. Not driven by a key in the runners |
| #269 | Windows: no audio with a 24-bit / 96 kHz output device | The custom WASAPI renderer is gone: the media engine's audio renderer converts to the device's mix format. Not testable automatically (needs that device format) |
| #250 | `kotlinx-coroutines-test` at runtime | Not a dependency of the module |

## Windows

- **Sessions are registry ids**, never pointers; a call on a released id does nothing. `nLiveSessions()` is the leak oracle.
- **One D3D11 device per process** (video support, multithread-protected, WARP when there is no hardware), shared with the engines through one `IMFDXGIDeviceManager`; a removed device is replaced for the next session.
- **Frames**: a per-session render thread paced by a high-resolution waitable timer (4 ms; `Sleep` rounds to 15.6 ms) asks `OnVideoStreamTick`, and on a new frame `TransferVideoFrame`s it into an `R8G8B8A8` texture created with `D3D11_RESOURCE_MISC_SHARED_KEYEDMUTEX`, under `AcquireSync(0)`/`ReleaseSync(0)` (the protocol `TextureView` uses on its side). A new video size reallocates the texture and publishes a new `TextureViewSource`; every frame calls `markFrameAvailable`, which only redraws.
- **Locks**: engine calls and the texture are under the session lock; `EventNotify` takes none (it reads through its own engine reference, `engineRef()`, so a release in flight cannot free the engine under it) and never commands the engine. Nothing calls into the JVM under a lock.
- **Release** marks the session released, joins the render thread, then `Shutdown()`s the engine: nothing reaches the JVM after it returns.
- **COM**: `CoIncrementMTAUsage` at load gives every thread that calls in the implicit MTA.
- **Errors**: `NS_E_SERVER_NOT_FOUND` (0xC00D0035) is what the network source reports for a host that refuses or does not answer, after about 15 s of retries (`NetworkError`); `HTTP_E_STATUS_*` and missing files are `SourceError`.
- **Seeks**: one in flight at a time. A seek asked meanwhile waits (only the latest) and the render thread issues it once the current one landed: Media Foundation drops a seek issued mid-seek, and ASF sources do not always answer with `SEEKED` (a seek the engine stopped working on 250 ms ago is over). An adaptive source (HLS, DASH) sometimes answers a paused seek with `SEEKED` and never hands over the frame (about two runs in five of `hls-seek-frame-exact` + `dash-seek-frame-exact`): when no frame at the target (within 250 ms) follows 300 ms after it landed, the render thread seeks 1 s away and back through the seek queue, up to three times (seeking to the same time again does nothing).
- **Loops** are the engine's (`SetLoop`): it wraps by seeking to 0, so a `SEEKED` none of ours asked for while looping is a wrap (`onLooped`).
- **Paused position**: the start of the frame last transferred (`OnVideoStreamTick`'s presentation time, rounded up to the millisecond).
- `NUCLEUS_MEDIA_TRACE=1` prints every engine event and command on stderr.

## macOS

- **Sessions are registry ids**, as on Windows; `nLiveSessions()` is the leak oracle.
- **One serial dispatch queue per session** runs every AVFoundation call, every event and every frame. KVO, notifications and seek completions only hop onto it. `release()` marks the session released on that queue, synchronously (`dispatch_sync`): nothing reaches the JVM after it returns. Callbacks attach GCD threads as daemons once, detached by a `pthread` key destructor.
- **Frames**: the queue polls the `AVPlayerItemVideoOutput` every 4 ms (`itemTimeForHostTime(CACurrentMediaTime())`); a new BGRA, IOSurface-backed pixel buffer goes through `CVMetalTextureCache` and one Metal draw into the session's own IOSurface, waited for before `onFrame` (`TextureView` copies the surface when it draws, so it must hold a whole frame by then). A new size allocates a new IOSurface and publishes a new `nucleusIOSurfaceTextureSource` (which retains it; the native side drops its own reference).
- **Rotation**: `AVPlayerItemVideoOutput` hands frames as stored, `AVPlayerLayer` would turn them. The draw applies the inverse of the track's `preferredTransform` (quarter turns and mirrors) in the fragment shader, so `TextureView` gets the displayed picture and the displayed size.
- **Seeks** are zero-tolerance (`toleranceBefore` = `toleranceAfter` = 0): the frame containing the target. AVPlayer cancels a seek still running when another starts (`finished = NO`); only the latest one is answered.
- **Paused position**: the presentation time of the frame last drawn (`itemTimeForDisplay`), rounded up to the millisecond.
- **Loops** are native: `actionAtItemEnd = None` while looping, the end notification seeks back to 0 on the queue and reports `onLooped`.
- **Precise timing** (`AVURLAssetPreferPreciseDurationAndTimingKey`, the `duration` key loaded before `onReady`): exact durations and seeks on every container. Depending on the OS version AVFoundation leaves out the AAC encoder's priming samples (2112, 44 ms at 48 kHz): `colors-6s.mp4` lasts 6.015 s on macOS 27 like on every other engine, but 6.000 s on iOS 26.2 (its audio then ends at 5.972 s, the video's 6.000 s wins), and `audio-only-3s.m4a` may read 2.964 s instead of 3.008 s (the scenario accepts both).
- **Errors**: a missing file is checked before AVFoundation sees it (it would report an unspecific `AVErrorUnknown`). Otherwise the first error of the `NSUnderlyingErrorKey` chain that says what it is: `NSURLErrorDomain` (404 is `NSURLErrorFileDoesNotExist`, -1100; "cannot connect" and other transport failures are `NetworkError`), `AVFoundationErrorDomain` (`AVErrorFileFailedToParse` -11829 and `AVErrorFileFormatNotRecognized` are `SourceError`, the decoder ones `CodecError`), CoreMedia's HTTP statuses (-12930..-12949). AVFoundation streams HTTP with byte ranges only: a server that ignores `Range` fails with `AVErrorOperationInterrupted` (-11850).
- **Metadata**: audio channels and sample rate from the track's `AudioStreamBasicDescription` (exact), the frame rate from `nominalFrameRate`, the MIME type from the file extension (`UTType`).
- **HLS** (see HLS): the asset of a playlist has no tracks; the item's (`AVPlayerItemTrack.assetTrack`, those of the variant playing) and its duration (indefinite when live, so 0) are read instead, the size from `presentationSize` while the track does not know it. Frames need no frame rate here (the paused position is the drawn frame's own time).
- `NUCLEUS_MEDIA_TRACE=1` prints every engine event on stderr.

## iOS

- One `AVPlayer` per session, every call and event on the main queue (`AVPlayerLayer` lives there). Same precise timing, zero-tolerance seeks, native loop, error classification and audio metadata as macOS.
- **Paused position**: `AVPlayerLayer` shows the frame containing the player's time; its start comes from the video track's `minFrameDuration` (exact at constant frame rates). An HLS track has none: the master playlist's `FRAME-RATE` does it, read from `AVURLAsset.variants` (`videoAttributes.nominalFrameRate`, the `variants` key loaded with the others).
- **HLS**: tracks, duration and size from the item, as on macOS; the same error log rule.
- **Conformance runner**: `examples/media-player-ios-conformance`, a bare UIKit app (Kotlin/Native executable, no Xcode project) hosting real `VideoPlayerSurface`s in Compose, run on the booted simulator by `scripts/ios-media-player-conformance.sh [scenario] [udid]`. It reads the fixtures in place (a simulator app sees the Mac's file system) and gets its 404 from a server on the Mac's loopback. The video of an `AVPlayerLayer` is not in a snapshot of the app's own views, so the frame is read back from the decoder: an `AVPlayerItemVideoOutput` attached through `createInstrumentedVideoPlayerState` (`@InternalMediaPlayerApi`) **before the item's player exists** (one added to an item already playing under an `AVPlayerLayer` stops its clock), turned through the track's rotation as the layer shows it. A `kCVPixelBuffer…Key` constant is a `CFStringRef` in Kotlin/Native: a Kotlin map keyed by it is not bridged and the attributes are silently dropped; key by the string value.
- A test process without an app (`iosSimulatorArm64Test`) is no host for AVPlayer: after the first player every item fails with `AVErrorUnknown` / -12746. Hence the app.

## Android

- One `ExoPlayer` per session, on the main looper (commands posted there; the position cached by a 50 ms poll).
- **Seek** lands on the frame containing the target: ExoPlayer shows the first frame at or after the position, so the session aims 1 ms before the start of that frame (from the track's frame rate).
- **Paused position**: the frame handed to the surface (`VideoFrameMetadataListener`). A `TextureView` surface arriving while paused (first layout, a recomposed surface) gets the held frame back by a seek, aimed 1 ms early when ExoPlayer already sits there (a seek to its own position keeps the decoder's next frame). The `PlayerView` is created once the media is ready, so it is laid out at the video's aspect from the start: a `TextureView` resized after its first frame drops the picture.
- Start as soon as 250 ms are buffered (ExoPlayer waits 2.5 s by default); HTTP 4xx is never retried.
- HLS through `media3-exoplayer-hls`; a live item reports duration 0 (ExoPlayer gives the live window's).
- Loops with `REPEAT_MODE_ONE`; a wrap is the `AUTO_TRANSITION` discontinuity.

## HLS

- Fixture: `hls.m3u8`, `colors-6s.mp4`'s numbered frames and tone as three 2 s fMP4 segments (`hls-0.m4s`… with `hls-init.mp4`), plus `hls-live.m3u8` (the same segments, no end) and `hls-broken.m3u8` (its second segment missing). Each is a master playlist over a media playlist, as streams are published: browsers want its `CODECS`, and `FRAME-RATE` is how ExoPlayer learns the frame rate of fMP4 segments (their init segment has no sample table), without which a seek cannot be aligned to the frame. The Android engine also learns the frame rate from the frames it shows, for streams without the attribute (a paused seek before any playback is then not frame-aligned).
- The generator encodes each segment on its own, so each starts on a key frame: Media Foundation's H.264 encoder ignores a GOP size and a forced key frame lands on whatever frame it is still encoding. Its fragmented MP4 (fragments of a third of a second, absolute data offsets, no `tfdt`) is re-muxed by hand into one `moof` (with `tfdt`) and one `mdat` per segment.
- The init segment carries an identity edit list (`edts` / `elst`: the whole media from its time 0) in each track, as packagers write it; Media Foundation's `moov` has none, the generator adds it. Without one, AVFoundation's HLS never presents the stream's last video frame (not at the end, not after a seek into it), while every other engine does.
- Served over HTTP by every runner (`ConformanceHost.httpFixtureUri`): the desktop and Android fixture servers, Karma on the web, the iOS script's server on the Mac.
- **A module of its own**, `media-hls`, as Media3 ships `media3-exoplayer-hls`: an app that plays no HLS carries none of it. On Android it brings `media3-exoplayer-hls`, which `DefaultMediaSourceFactory` finds on the classpath by itself; on the web, hls.js (npm, `hlsjs` in the version catalog), whose player registers with the web engine (`WebStreaming`, `@InternalMediaPlayerApi`) when the module loads (`@EagerInitialization`, one file per web target) and imports hls.js on the first `.m3u8` only. Media Foundation and AVFoundation play HLS natively: those targets carry nothing. Without `media-hls`, an `.m3u8` fails with `SourceError` on Android and plays through the browser's own HLS, where it has one, on the web.
- Engines: Media Foundation's own HLS source; ExoPlayer with `media3-exoplayer-hls` (`isCurrentMediaItemLive` → duration 0); AVPlayer natively (on macOS and iOS: tracks and duration from the item, a refused segment found in the item's error log, see each platform); on the web hls.js over MSE wherever the browser has MSE (the same in every browser: Chrome's native HLS has no usable live support, Firefox has none), native HLS elsewhere.

## Web

- One `<video>` per session, never added to the page. `VideoPlayerSurface` (`media-player`) draws it in Compose's canvas: a `WebGLRenderTarget` of the video's pixel size, each frame copied into its texture with `texSubImage2D` (flipped to the framebuffer's rows; a GPU copy), drawn with `Image(target.painter, contentScale = …)`. The video is therefore ordinary Compose content: `ContentScale`, clipping, transforms, the subtitles and the overlay compose with it, with no z-index, no hole cut in the canvas and no element to position (what ComposeMediaPlayer did with `WebElementView`, deprecated, at `z-index: -1`). Compose 1.13 or later.
- Frames are copied on every Compose frame while playing, and for a few frames after `loadeddata` / `seeked` / `resize` / `play` while paused; nothing runs while paused and idle. `requestVideoFrameCallback` cannot pace it: it never fires for an element outside the page, nor for one hidden under the canvas (measured: 0 and 2 callbacks per second of video).
- **Fullscreen** is the browser's (`requestFullscreen` on the page, the fullscreen layout filling it); leaving it with Esc or the browser's UI turns `isFullscreen` off (ComposeMediaPlayer#251). Only a fullscreen the player entered is left. Not driven by a runner (it needs a user gesture).
- A `MediaError` 4 (the spec folds every failure before the metadata into it) is told apart with a `HEAD` fetch in `no-cors` mode: rejected is the network, answered is the source.
- **Paused position**: the element's `currentTime`, inside the frame it shows (no `displayedFrameMs`: see above).
- Loops with the element's `loop`; its wrap is a `seeked` none of ours asked for.
- HLS through hls.js (see HLS): `liveDurationInfinity` so a live stream's duration is Infinity as natively, and an HTTP 4xx ends playback at once (hls.js would retry a missing segment for minutes, switching back to the same single variant).

## What changed from ComposeMediaPlayer

- One implementation of the player instead of six (Windows 1400 lines, macOS 1465, Linux 905, Android 927, iOS 830, web 1100); the platform code is now its engine only.
- Windows: the source-reader pipeline (CPU BGRA copies into Skia bitmaps, its own audio renderer, a separate HLS player) replaced by the media engine and `TextureView`.
- Behaviours that differed and now follow the contract: `stop()` (Android dropped the media), volume applied only while playing (iOS), invented audio metadata (iOS reported 2 channels / 44.1 kHz for every file), loop by the engine with platform-specific restart timing, Android's silent player re-creation after a decoder error (now an error), Android's screen-lock pause, the web's CORS retry, desktop `DefaultVideoPlayerState` copying subtitle state once instead of delegating, `PreviewableVideoPlayerState` mixing milliseconds and seconds.
- No AWT: the fullscreen player is a Nucleus `Window` in real fullscreen; logging is `java.util.logging` (`dev.nucleusframework.mediaplayer`) on the desktop.
- API: one `VideoPlayerState` everywhere, so the per-OS desktop states (`WindowsVideoPlayerState`, `MacVideoPlayerState`, `LinuxVideoPlayerState`) and `openFullscreenWindow` / `openFullscreenView` / `FullscreenManager` are gone (fullscreen is `isFullscreen` on every platform), as is the web's `Modifier.videoRatioClip` (no hole to cut). `PlatformFile.getUri()` (now in `media-engine`) and Android's `AutoPipEffect` stay public. The logging switches are `allowMediaPlayerLogging` / `mediaPlayerLoggingLevel`.

## Not done

- Linux engine: the previous CPU-copy backend was removed with the per-OS states; `desktopEngine()` reports an error there until its session lands (GStreamer with DMA-BUF / VA-API output through `nucleusYuvDmaBufTextureSource`, CPU upload only for software decoders). It must pass the desktop runner.
- iOS runs on the simulator only so far; no device run.
