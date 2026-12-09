# Windows: subtitle tracks of Matroska files, then Ogg / FLV (plan)

The Windows remainder of PR #1068 (`feat/media-rich-subtitles`, base `nucleus-3.1`), for an agent
working **on a Windows machine**. The macOS / iOS side, the web (MSE remux, `DemuxedMsePlayer`) and
everything shared are done and verified;
none of the Windows side below has been written or run. Read first: `CLAUDE.md`,
[`media-player.md`](media-player.md) (sections "Subtitle files", "Styled in-stream cues",
"Demuxed containers (macOS, iOS, web)", "Windows"), and `engine/demuxed/` in `media-engine`.

## Where things are

- Windows plays everything through `WindowsPlaybackEngine` → `mediaplayer_windows.cpp`: one
  `IMFMediaEngine` per session, frames copied GPU to GPU into a shared keyed-mutex D3D11 texture.
  It reports **no subtitle carried by the media** (tried: `IMFTimedText` delivered WebVTT cues about
  one run in two and destabilised the engine). Media Foundation plays Matroska / WebM with the codecs
  Windows has; it refuses Ogg and FLV.
- The shared pieces, all common Kotlin, all tested:
  - `demux/`: Media3's Matroska / Ogg / FLV extractors, `Demuxer` (sniff, prepare, pull samples
    from a `RandomAccessSource`; `DemuxedSources.open` makes one from a file, an HTTP(S) URL read
    with ranges, or a stored download).
  - `engine/demuxed/DemuxedText`: one subtitle sample → `SubtitleCue` (SSA / ASS with the script
    header, PGS, SubRip, WebVTT). `ClosedCaptions`: CEA-608 / 708 from H.264 / H.265 SEI.
  - `engine/demuxed/DemuxedPlaybackSession` + `SampleRenderer`: the whole player but decoding;
    macOS implements `SampleRenderer` in `nucleus_sample_renderer_macos.m` / `MacSampleRenderer`,
    routed by `RoutingPlaybackEngine` (`desktop/DesktopEngine.kt`).
- Cues reach the app through `SessionListener.onStyledCues` (`MediaPlaybackState.subtitleCues`),
  drawn by `VideoPlayerSurface`; tracks through `onTracks` (`MediaTrack`, type `TEXT`).

## Phase A: subtitle tracks of Matroska files while Media Foundation plays (do first)

Goal: an `.mkv` / `.webm` played by Media Foundation lists its subtitle tracks and shows the chosen
one, styled, in sync. Media Foundation keeps the picture and the sound.

1. A session decorator in `engine/demuxed/` (common, engine-agnostic), e.g.
   `SubtitleSidecarSession(inner: PlaybackSession, item, openSource, ioDispatcher)`, with a
   `SessionListener` wrapper:
   - When the item is Matroska (`DemuxedContainers.hasExtension` / `hasMagic`), it opens a second
     `Demuxer` on the same URI in a coroutine, prepares it, and keeps the `TRACK_TYPE_TEXT` tracks
     whose `DemuxedText(format).supported`.
   - It reads the text samples into a cue list: every sample of the file, read once. Matroska
     interleaves text with video, so this reads the whole file; acceptable for a local file, so
     for HTTP do it only when the file is local or stored, unless you find a cheaper way such as
     Cues-based reads.
   - **Tracks:** merges them into the inner session's `onTracks` with ids `t:sidecar:<id>`. It
     answers `selectTrack` / `clearTrackSelection(TEXT)` for those ids itself; every other id goes
     to the inner session.
   - **Cues:** on a tick (the state polls `positionMs`; a 40 ms timer is fine), it calls
     `onStyledCues` with the cues active at `inner.positionMs`. A seek needs nothing special: cues
     are looked up by time. PGS samples end the previous display set (`samplesEndPrevious`).
   - It releases its demuxer and coroutine in `release()`, before or after the inner session.
2. Wire it in `WindowsPlaybackEngine.open` (or in `desktopEngine` for Windows) for Matroska items.
   Leave macOS alone: its demuxed engine already does this.
3. Tests:
   - A common unit test of the decorator with a fake inner session and the `tracks-6s.mkv` fixture
     (English SubRip track: "First cue" 1.0–2.0 s, "Second cue" 3.0–4.5 s).
   - A new fixture with ASS and PGS tracks: extend `media-player/fixtures/generator/gen_containers.sh`,
     e.g. mux `colors-6s.mp4` with a small `.ass` and a `.sup`; ffmpeg copies both into Matroska.
   - A conformance scenario in `examples/media-player-conformance`, e.g.
     `mkv-subtitle-track-cues`, run with `-PmediaE2e=true` on Windows: select the track, check the
     cue texts and times against the fixture to the frame, and that clearing the selection empties
     `subtitleCues`.
   - The visual check: `media-player-demo <file.mkv> track:0`, and a screenshot.

## Phase B: Ogg and FLV (and Matroska codecs Windows lacks) through the demuxed engine

Goal: the `ogg-*`, `flv-*` (and `webm-*` / `mkv-*`) container scenarios pass on Windows, as on
macOS. Larger job: a `SampleRenderer` for Windows.

1. Native `media-engine/src/main/native/windows/sample_renderer_windows.cpp`, in the same DLL as
   `mediaplayer_windows.cpp`, so CI and loading need no change; if you make a new library, follow
   "Adding a Native JNI Module" in `CLAUDE.md`.
   - **Video:** a decoder `IMFTransform` per codec (H.264 `CLSID_MSH264DecoderMFT`; HEVC, VP9 and
     AV1 when their Store extensions are installed, else a clear `configureVideo` refusal).
     - Set up D3D11 through `IMFDXGIDeviceManager` on the shared device of `mediaplayer_windows.cpp`.
     - Samples arrive with 4-byte NAL lengths (see `SampleRenderer`'s KDoc); H.264 / HEVC MFTs
       want Annex B, so convert back.
     - Output NV12, then convert with `ID3D11VideoProcessor` into the session's shared BGRA
       texture, the same handoff as the Media Foundation sessions (read
       `tao-windows-presentation.md` and `DesktopVideoSink`).
     - Frames come back asynchronously through `onFrameDecoded`; `presentFrame` / `releaseFrame`
       as on macOS.
   - **Audio:**
     - Decode with MFTs for AAC, MP3, FLAC and Opus (Windows 10 1809+ ships an Opus decoder; check
       it). Vorbis only with the "Web Media Extensions", else refuse it the way macOS does.
     - Output float32 through WASAPI shared mode (`IAudioClient`), with `audio_effect.h` (the same
       RBJ filters and gain) applied in place.
     - The clock is the audio clock (`IAudioClock`). With no audio track, use a
       QueryPerformanceCounter clock.
     - Rate ≠ 1 with pitch kept needs time stretching. The MF engine gets it for free; here,
       either a WSOLA of ours or the `CLSID_CResamplerMediaObject` path. Document a deviation
       rather than ship something wrong.
   - **Leaks:** count renderers in the existing `nLiveSessions()`. `release()` waits for the
     frames in flight.
2. Kotlin, `jvmMain/.../windows/`: `WindowsSampleBridge` (JNI, `@JvmStatic external`),
   `WindowsSampleRenderer` (implements `SampleRenderer`), and `WindowsDemuxedEngine` (copy
   `MacDemuxedEngine`). In `DesktopEngine.kt`, route Windows like macOS:
   `RoutingPlaybackEngine(WindowsPlaybackEngine(...), WindowsDemuxedEngine(...), DemuxedSources::routes)`.
   Phase A's decorator then only serves Matroska files you keep on Media Foundation, if any.
3. GraalVM: add the new JNI classes and methods to the module's `reachability-metadata.json`.
4. Run `ContainerConformance` with `-PmediaE2e=true` (and the torture pass) on Windows.
   Fix the failures, or document each deviation in `media-player.md` as the macOS section does.

## Also unverified on Windows in this PR

- Offline DASH and Smooth Streaming: run `offline-dash` and `offline-smooth`. A stored Smooth
  copy is documented as playing no more than online.
- The whole conformance suite, for regressions from the shared changes (`MediaPlaybackState`
  cues, the moved subtitle parsers, `VideoSurfaceLayout` now drawing cues with `SubtitleCueLayer`).

## Rules

- No reflection (GraalVM). JUL loggers, no `println`. Comments in English. `explicitApi`, KDoc on
  public API, `./gradlew apiDump` when the API changes. Every native JNI exception path uses
  `nucleus_jni_clear_exception`.
- No GPL / LGPL code; Media3 ports keep their header and their row in THIRD_PARTY_NOTICES §12.
- Commit on `feat/media-rich-subtitles` (or a branch from it); update this file or delete it once done.
