#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="$SCRIPT_DIR/build"
OUTPUT_DIR="${NATIVE_LIBS_OUTPUT_DIR:-$SCRIPT_DIR/../../resources/nucleus/native}"

echo "=== Building Linux nucleus_mediaplayer (GStreamer) ==="
echo "Output dir: $OUTPUT_DIR"

# Clean and create build directory
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR"

cd "$BUILD_DIR"
cmake "$SCRIPT_DIR" -DCMAKE_BUILD_TYPE=Release
cmake --build . --parallel

echo "=== Build completed ==="

# Show output location
ARCH=$(uname -m)
case "$ARCH" in
    x86_64|amd64)
        echo "Output: $OUTPUT_DIR/linux-x64/libnucleus_mediaplayer.so"
        ;;
    aarch64|arm64)
        echo "Output: $OUTPUT_DIR/linux-aarch64/libnucleus_mediaplayer.so"
        ;;
    *)
        echo "Output: $OUTPUT_DIR/linux-$ARCH/libnucleus_mediaplayer.so"
        ;;
esac
