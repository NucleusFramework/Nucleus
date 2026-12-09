#!/bin/bash
# Compiles the AVPlayer backend (nucleus_mediaplayer_macos.m), the demuxed sessions' sample
# renderer (nucleus_sample_renderer_macos.m, VideoToolbox + AudioToolbox) and the Metal frame
# target they share (frame_target.m) into per-architecture dylibs (arm64 + x86_64).
#
# Prerequisites: Xcode command-line tools (clang).
# Usage: ./build.sh

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC=(
    "$SCRIPT_DIR/nucleus_mediaplayer_macos.m"
    "$SCRIPT_DIR/nucleus_sample_renderer_macos.m"
    "$SCRIPT_DIR/frame_target.m"
)
NATIVE_COMMON="$SCRIPT_DIR/../../../../../native-common"
OUTPUT_DIR="${NATIVE_LIBS_OUTPUT_DIR:-$SCRIPT_DIR/../../resources/nucleus/native}"
OUT_DIR_ARM64="$OUTPUT_DIR/darwin-aarch64"
OUT_DIR_X64="$OUTPUT_DIR/darwin-x64"

if [ -z "${JAVA_HOME:-}" ]; then
    JAVA_HOME=$(/usr/libexec/java_home 2>/dev/null || true)
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -d "$JAVA_HOME/include" ]; then
    echo "ERROR: JNI headers not found (set JAVA_HOME)." >&2
    exit 1
fi

mkdir -p "$OUT_DIR_ARM64" "$OUT_DIR_X64"

COMMON_FLAGS=(
    -dynamiclib
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/darwin" -I"$NATIVE_COMMON"
    -framework Foundation
    -framework CoreGraphics
    -framework MediaToolbox
    -framework VideoToolbox
    -framework AudioToolbox
    -framework AVFoundation
    -framework CoreMedia
    -framework CoreVideo
    -framework IOSurface
    -framework Metal
    -framework QuartzCore
    -framework UniformTypeIdentifiers
    -mmacosx-version-min=11.0
    -fobjc-arc
    -O2
    -fvisibility=default
    -Wall
    -Wno-unused-parameter
    -Wl,-dead_strip
)

clang -arch arm64 "${COMMON_FLAGS[@]}" -o "$OUT_DIR_ARM64/libnucleus_mediaplayer.dylib" "${SRC[@]}"
strip -x "$OUT_DIR_ARM64/libnucleus_mediaplayer.dylib"
clang -arch x86_64 "${COMMON_FLAGS[@]}" -o "$OUT_DIR_X64/libnucleus_mediaplayer.dylib" "${SRC[@]}"
strip -x "$OUT_DIR_X64/libnucleus_mediaplayer.dylib"

echo "Built per-architecture dylibs:"
ls -lh "$OUT_DIR_ARM64/libnucleus_mediaplayer.dylib" "$OUT_DIR_X64/libnucleus_mediaplayer.dylib"
