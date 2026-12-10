# Media player fixtures

Shared by every conformance runner (`examples/media-player-conformance`). Every video fixture is
H.264 Constrained Baseline at 30 fps (no B-frames) with AAC 48 kHz stereo sound, one colour per
second and its frame number painted in a bottom band (`generator/gen_fixtures.cpp`), so a runner
reads back which frame is on screen.

| Files | Made by | What for |
|---|---|---|
| `*.mp4`, `*.m4a`, `tone-4s.*` (mp3, flac, wav), `silence-gap-8s.wav`, `rotated-2s.mp4`, `corrupt.mp4`, `colors-2s.wmv` | `generator/gen_fixtures.cpp` (`build.bat`) | the core contract |
| `hls*`, `trk-*`, `dash*`, `smooth*` | `generator/gen_fixtures.cpp` | adaptive streaming, tracks, timed metadata |
| `colors-6s.mkv`, `long-60s.mkv`, `video-only-3s.mkv`, `portrait-2s.mkv`, `audio-only-3s.mka` | `generator/gen_containers.sh`: the MP4s' streams copied into Matroska | `mkv-*` scenarios (demuxed engine, macOS / iOS) |
| `colors-6s.flv`, `long-60s.flv`, `video-only-3s.flv`, `portrait-2s.flv` | `gen_containers.sh`: stream copy, `add_keyframe_index` | `flv-*` |
| `colors-6s.webm` | `gen_containers.sh`: lossless VP9 (key frame every 3 s) + Opus | `webm-*` |
| `tone-4s.opus`, `tone-4s.ogg` (Vorbis), `tone-4s.oga` (FLAC in Ogg) | `gen_containers.sh` from `tone-4s.wav` | `ogg-audio-format-*` |
| `tracks-6s.mkv` | `gen_containers.sh`: English (default) and French AAC, an English SubRip track ("First cue" 1.0–2.0 s, "Second cue" 3.0–4.5 s) | tracks and cues of the demuxed engine |
| `colors-6s-mpeg4.mkv`, `colors-6s-mpeg2.mkv`, `colors-2s-vc1.mkv`, `colors-6s-hevc.mkv` | `gen_containers.sh`: MPEG-4 Part 2 and MPEG-2 near-lossless, the WMV's VC-1 stream copied (VfW FourCC), HEVC lossless | `codec-*` (Windows' own decoders, the missing-codec remedy) |
| `chapters-6s.mkv` | `gen_containers.sh`: `colors-6s.mp4` with three titled chapters, 0–2, 2–4, 4–6 s | `chapters` |
| `dts-6s.mkv` | `gen_containers.sh`: default DTS audio track, then AAC | `refused-audio-track` |
| `corrupt.mkv` | `gen_containers.sh`: `colors-6s.mkv`'s header up to its first Cluster, then deterministic noise | fails before ready |

Matroska and FLV store times in milliseconds: frame 136 is at 4 533 ms there, 4 533.33 ms in the
MP4. The demuxed engine snaps them back onto the frame grid.

Regenerate the remuxed set with `generator/gen_containers.sh` (needs `ffmpeg` with libvpx and
libopus, and `openssl`); it is deterministic.
