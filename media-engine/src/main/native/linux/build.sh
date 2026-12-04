#!/bin/bash
# Builds libnucleus_mediaplayer.so (GStreamer playbin3 + a GL/DMA-BUF video output) for the
# host's architecture.
#
# Prerequisites: libgstreamer1.0-dev, libgstreamer-plugins-base1.0-dev (app, video, audio, gl,
# pbutils), libegl-dev, a JDK (JAVA_HOME with jni.h). GBM is dlopen-ed at run time.
# Usage: ./build.sh

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
NATIVE_COMMON="$SCRIPT_DIR/../../../../../native-common"
OUTPUT_DIR="${NATIVE_LIBS_OUTPUT_DIR:-$SCRIPT_DIR/../../resources/nucleus/native}"

if [ -z "${JAVA_HOME:-}" ] && command -v javac >/dev/null 2>&1; then
    JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -f "$JAVA_HOME/include/jni.h" ]; then
    echo "ERROR: JAVA_HOME unset or missing jni.h. Set JAVA_HOME to a JDK." >&2
    exit 1
fi

case "$(uname -m)" in
    x86_64|amd64) OUT_DIR="$OUTPUT_DIR/linux-x64" ;;
    aarch64|arm64) OUT_DIR="$OUTPUT_DIR/linux-aarch64" ;;
    *) OUT_DIR="$OUTPUT_DIR/linux-$(uname -m)" ;;
esac
mkdir -p "$OUT_DIR"

PKGS="gstreamer-1.0 gstreamer-app-1.0 gstreamer-video-1.0 gstreamer-audio-1.0 gstreamer-gl-1.0 gstreamer-pbutils-1.0 egl"
CC="${CC:-cc}"
TEST_BIN="$(mktemp "${TMPDIR:-/tmp}/nucleus-buffered-ranges.XXXXXX")"
trap 'rm -f "$TEST_BIN"' EXIT
"$CC" -std=c11 -Wall -Wextra -I"$SCRIPT_DIR" "$SCRIPT_DIR/tests/buffered_ranges_test.c" \
    $(pkg-config --cflags --libs gstreamer-1.0) -o "$TEST_BIN"
"$TEST_BIN"

OUT="$OUT_DIR/libnucleus_mediaplayer.so"
"$CC" -shared -fPIC -O2 -std=gnu11 -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter \
    -I"$SCRIPT_DIR" -I"$NATIVE_COMMON" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    $(pkg-config --cflags $PKGS) \
    "$SCRIPT_DIR/nucleus_mediaplayer_linux.c" "$SCRIPT_DIR/video_output.c" \
    $(pkg-config --libs $PKGS) -ldl -lm -lpthread \
    -Wl,--no-undefined -Wl,--as-needed \
    -o "$OUT"
strip --strip-unneeded "$OUT" || true
echo "Built $OUT"
