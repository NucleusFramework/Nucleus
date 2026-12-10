#!/bin/bash
# Derives the Matroska / WebM / FLV / Ogg fixtures from the frame-numbered MP4 fixtures that
# gen_fixtures.cpp writes (see ../README.md). Run from anywhere: ./gen_containers.sh
#
# H.264 + AAC go into Matroska and FLV as they are (stream copy, no re-encode): the frame
# numbers stay bit-exact. WebM needs VP9 + Opus: VP9 is encoded losslessly, so every frame-number
# block still reads exactly. The Ogg files encode the 440 Hz tone.
#
# Prerequisites: ffmpeg with libvpx-vp9 and libopus (any OS; `brew install ffmpeg`).

set -euo pipefail

cd "$(dirname "$0")/.."
FF=(ffmpeg -hide_banner -loglevel error -y)
CLEAN=(-map_metadata -1 -fflags +bitexact)

for name in colors-6s long-60s video-only-3s portrait-2s; do
    "${FF[@]}" -i "$name.mp4" -c copy "${CLEAN[@]}" "$name.mkv"
    # The key frame index in onMetaData is what makes an FLV seekable.
    "${FF[@]}" -i "$name.mp4" -c copy -map_metadata -1 -flvflags add_keyframe_index "$name.flv"
done
"${FF[@]}" -i audio-only-3s.m4a -c copy "${CLEAN[@]}" audio-only-3s.mka

# Ogg: Opus (decoded by every platform's OS), Vorbis (no Apple decoder), FLAC.
"${FF[@]}" -i tone-4s.wav -c:a libopus -b:a 96k "${CLEAN[@]}" tone-4s.opus
"${FF[@]}" -i tone-4s.wav -c:a vorbis -strict -2 -ac 2 "${CLEAN[@]}" tone-4s.ogg
"${FF[@]}" -i tone-4s.wav -c:a flac "${CLEAN[@]}" -f ogg tone-4s.oga

# WebM: lossless VP9 keeps the frame numbers readable; key frames every 3 s like the MP4.
"${FF[@]}" -i colors-6s.mp4 -c:v libvpx-vp9 -lossless 1 -g 90 -row-mt 1 -c:a libopus -b:a 96k \
    "${CLEAN[@]}" colors-6s.webm

# Tracks: two audio languages (the same tone of colors-6s) and an English SRT subtitle track.
SRT="$(mktemp -t nucleus-subs).srt"
printf '1\n00:00:01,000 --> 00:00:02,000\nFirst cue\n\n2\n00:00:03,000 --> 00:00:04,500\nSecond cue\n\n' > "$SRT"
"${FF[@]}" -i colors-6s.mp4 -i "$SRT" -map 0:v -map 0:a -map 0:a -map 1:s -c copy -c:s srt \
    -metadata:s:a:0 language=eng -metadata:s:a:0 title=English \
    -metadata:s:a:1 language=fre -metadata:s:a:1 title=Français \
    -metadata:s:s:0 language=eng -metadata:s:s:0 title=English \
    -disposition:a:0 default -disposition:a:1 0 -disposition:s:0 0 \
    -fflags +bitexact tracks-6s.mkv
rm -f "$SRT"

# Codecs Windows decodes through its own MFTs (#1069): MPEG-4 Part 2, MPEG-2 (no B-frames, key
# frames every 3 s, near-lossless so the frame numbers read), VC-1 (the WMV3 stream of
# colors-2s.wmv, stored as a VfW FourCC) and HEVC (lossless).
"${FF[@]}" -i colors-6s.mp4 -map 0:v -map 0:a -c:v mpeg4 -vtag XVID -q:v 1 -g 90 -bf 0 -c:a copy \
    "${CLEAN[@]}" colors-6s-mpeg4.mkv
"${FF[@]}" -i colors-6s.mp4 -map 0:v -map 0:a -c:v mpeg2video -q:v 1 -g 90 -bf 0 -c:a copy \
    "${CLEAN[@]}" colors-6s-mpeg2.mkv
"${FF[@]}" -i colors-2s.wmv -c copy "${CLEAN[@]}" colors-2s-vc1.mkv
"${FF[@]}" -i colors-6s.mp4 -map 0:v -map 0:a -c:v libx265 \
    -x265-params lossless=1:keyint=90:bframes=0:log-level=error -c:a copy "${CLEAN[@]}" colors-6s-hevc.mkv

# Chapters: three, two seconds each, titled.
CHAPTERS="$(mktemp -t nucleus-chapters).txt"
printf ';FFMETADATA1\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=2000\ntitle=Red and green\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=2000\nEND=4000\ntitle=Blue and yellow\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=4000\nEND=6000\ntitle=Magenta and cyan\n' > "$CHAPTERS"
"${FF[@]}" -i colors-6s.mp4 -i "$CHAPTERS" -map 0 -map_chapters 1 -map_metadata 1 -map_metadata:s -1 -c copy \
    -fflags +bitexact chapters-6s.mkv
rm -f "$CHAPTERS"

# A default audio track few platforms decode (DTS), then the AAC one: the player falls back to
# the AAC and lists the DTS one as unsupported.
"${FF[@]}" -i colors-6s.mp4 -map 0:v -map 0:a -map 0:a -c:v copy -c:a:0 dca -strict -2 -ar:a:0 48000 -c:a:1 copy \
    -metadata:s:a:0 language=eng -metadata:s:a:0 title=DTS -metadata:s:a:1 language=eng -metadata:s:a:1 title=AAC \
    -disposition:a:0 default -disposition:a:1 0 "${CLEAN[@]}" dts-6s.mkv

# A Matroska file whose clusters turn to noise right after its header: it fails before any frame
# (the contract's corrupt file errors before it is ready).
CLUSTER=$(python3 -c "import sys; print(open(sys.argv[1], 'rb').read().find(bytes.fromhex('1F43B675')))" colors-6s.mkv)
head -c "$CLUSTER" colors-6s.mkv > corrupt.mkv
# Deterministic noise, so the fixture does not change on every run.
head -c 20000 /dev/zero | openssl enc -aes-128-ctr -nosalt -pass pass:nucleus 2>/dev/null >> corrupt.mkv
