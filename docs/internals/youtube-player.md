# `youtube-player`

A YouTube video as a surface, the way `media-player`'s `VideoPlayerSurface` shows a file: `YouTubePlayerSurface(state)` hosts the official [IFrame Player API](https://developers.google.com/youtube/iframe_api_reference) with `controls=0` in a `webview` `WebView`, and `YouTubePlayerState` drives it. All `commonMain`; every platform is whatever `webview` runs on.

## Page and bridge

- The page (`YouTubePlayerHtml.kt`) loads `iframe_api`, builds one `YT.Player` and exposes `window.nucleusYouTube` (`load`, `play`, `pause`, `stop`, `seek`, `volume`, `mute`, `rate`, `snapshot`). Events go back through `kmpJsBridge.callNative('nucleusYouTube', json)`, queued and flushed every 100 ms until the bridge is injected.
- The state sends nothing before the player's `ready`; on `ready` it replays what was asked meanwhile (volume, mute, rate, then `load(id, time, wantsPlay)`). A new page (surface remounted, recomposed with new options) resumes at the last reported time.
- **Referer (error 153)**: YouTube refuses a player with no Referer, so the page is loaded with `baseUrl = https://<app id>/` (`NucleusApp.appId`, the package name, the bundle id). On Windows, `loadHtml(html, baseUrl)` serves the page from memory at that exact URL through `WebResourceRequested` (it used to load a data: URL whatever the `baseUrl`).
- **A `playVideo()` or a `seekTo()` made while `cueVideoById` is still cueing is dropped** by the player (it stays CUED at the cue's start, and may report a PAUSED that resets the wanted state). The page holds them and applies them once the cue ends (any state but UNSTARTED): seek and play → `loadVideoById` at the position, seek alone → cued again there, play alone → `playVideo()`; after 5 s without the cue ending it stops holding. Found by the torture: `multi` and `ended` (a `play()` right after the player is up), `storm` (load, seek, play in a row).
- **A `pauseVideo()` made while the player buffers is dropped** (a play just asked, a seek): the player starts anyway. The page pauses again any PLAYING / BUFFERING reported within 1.5 s of a `pause()` with no `play()` since (a user's own click on the video is not affected; one within that window after a scripted pause is undone). Found by `storm` (seek, play, pause in a row).
- **`unMute()` brings back the volume from before `mute()`**, not one set while muted (mute, `setVolume(4)`, unmute reads 5): the page sets the wanted volume again after `unMute()`. Found by `storm`.
- **`seekTo()` starts a cued video** (IFrame API: from any state but paused, it plays): a seek on a cued video cues it again at the new position instead.
- `seekTo` while paused: `getCurrentTime()` answers the old position for a moment and nothing ticks while paused, so the page reports the target, then what the player settled on 600 ms later.

## Policies

YouTube's [Required Minimum Functionality](https://developers.google.com/youtube/terms/required-minimum-functionality) and developer policies: the player's branding (title, logo, their links) is never hidden nor blocked from input, the Compose `overlay` is for playback controls only (a play button over the thumbnail is fine), autoplay only when the surface is mostly on screen and one autoplaying player at a time, at least 200×200. The module does not try to remove YouTube's UI.

## Overlay input (Windows)

Compose content in `overlay` is drawn by the NativeView blending overlay window over the WebView2 visual. A real mouse over that content lands on the overlay window, which dispatches into Compose; input reaching the Tao window itself (posted messages, automation, anything outside the overlay's regions) goes to Compose first and NativeView replays what it leaves unconsumed to WebView2. The WebView2 host used to feed WebView2 every raw message inside the view's rect, so the overlay never saw those (fixed in `webview`, see [webview.md](webview.md), Windows input).

## Torture

`./gradlew :youtube-player:jvmTest -PyoutubeTorture=true --tests '*YouTubeTortureTest*'` (headful, real network, ~3 min on Windows). Each scenario runs `torture/YouTubeTortureMain` in its own JVM (a real `nucleusApplication`, surfaces through the public composable, driven from a side thread) and writes `youtube-player/build/torture/youtube-<scenario>.log`. The oracle is the YouTube player itself (`window.nucleusYouTube.snapshot()`: state, time, duration, volume, mute, rate, video id), never the state's own bookkeeping; a test fails on any `CHECK fail` or a bridge handler that threw. One scenario: `-PyoutubeScenario=<name> --tests '*YouTubeTortureTest.named*'`; `-PyoutubeSeed`, `-PyoutubeIterations` as in `webview`.

| Scenario | Checks |
|---|---|
| `controls` | the initial video is cued, not played; play, pause, seek, volume, mute, speed, stop, load reach the player and the state mirrors it (time moves only while playing) |
| `before-ready` | everything asked before the player is up is replayed once it is |
| `storm` | seeded command storms settle on the last intent |
| `remount` | a surface gone leaves the state not ready; coming back, the player resumes the video where it was, a paused one stays paused |
| `options` | each change of host (privacy-enhanced or not), interface or caption language gives a new page whose player comes back and resumes where the video was |
| `errors` | malformed and unknown ids are reported as errors (not as loading); the next load clears the error and plays |
| `ended` | `ENDED` and `onPlaybackEnded` once; `loop` starts over without it |
| `multi` | three players in one window keep their own video, volume and mute; a `play()` right after ready plays |
| `lifecycle` | seeded create / remove churn at every stage: handles, `msedgewebview2` processes and threads come back |
| `input` (Windows) | a click on the Compose overlay reaches it and not the player, one on the video pauses YouTube; posted to the Tao window, then real clicks through the system input queue (moves the cursor for a moment) |

Test videos: `aqz-KE-bpKQ` (long), `M7lc1UVf-VE` (the API's sample), `jNQXAC9IVRw` (19 s, for `ended`).
