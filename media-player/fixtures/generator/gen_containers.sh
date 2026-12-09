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

# A Matroska file whose clusters turn to noise right after its header: it fails before any frame
# (the contract's corrupt file errors before it is ready).
CLUSTER=$(python3 -c "import sys; print(open(sys.argv[1], 'rb').read().find(bytes.fromhex('1F43B675')))" colors-6s.mkv)
head -c "$CLUSTER" colors-6s.mkv > corrupt.mkv
# Deterministic noise, so the fixture does not change on every run.
head -c 20000 /dev/zero | openssl enc -aes-128-ctr -nosalt -pass pass:nucleus 2>/dev/null >> corrupt.mkv
