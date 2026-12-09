#!/bin/bash
# Builds libnucleus_pdfium.dylib (a JNI forwarder per PDFium function + PdfiumMemory) for arm64 and x86_64,
# next to the bblanchon libpdfium.dylib it links (a sidecar, loaded from @loader_path).
#
# Prerequisites: Xcode command-line tools (clang), a JDK (JAVA_HOME), curl (PDFium download).
# Usage: ./build.sh

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SHARED="$SCRIPT_DIR/../shared"
NATIVE_COMMON="$SCRIPT_DIR/../../../../../native-common"
OUTPUT_DIR="${NATIVE_LIBS_OUTPUT_DIR:-$SCRIPT_DIR/../../resources/nucleus/native}"

if [ -z "${JAVA_HOME:-}" ]; then
    JAVA_HOME=$(/usr/libexec/java_home 2>/dev/null || true)
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -d "$JAVA_HOME/include" ]; then
    echo "ERROR: JNI headers not found (set JAVA_HOME)." >&2
    exit 1
fi

build_arch() {
    local arch="$1" archive="$2" out_dir="$OUTPUT_DIR/$3"
    local pdfium
    pdfium="$(bash "$SHARED/fetch_pdfium.sh" "$archive")"
    mkdir -p "$out_dir"

    # bblanchon's dylib names itself ./libpdfium.dylib (relative to the working directory):
    # ship a copy that names itself after its loader's directory instead, re-signed ad hoc.
    cp "$pdfium/lib/libpdfium.dylib" "$out_dir/libpdfium.dylib"
    chmod u+w "$out_dir/libpdfium.dylib"
    install_name_tool -id @loader_path/libpdfium.dylib "$out_dir/libpdfium.dylib" 2>/dev/null
    codesign --force --sign - "$out_dir/libpdfium.dylib" 2>/dev/null

    clang -arch "$arch" -dynamiclib -std=c11 -O2 -fvisibility=hidden \
        -Wall -Wextra -Wno-unused-parameter \
        -mmacosx-version-min=13.0 \
        -I"$SHARED" -I"$NATIVE_COMMON" -I"$pdfium/include" \
        -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/darwin" \
        "$SHARED/pdfium_jni_generated.c" "$SHARED/pdfium_jni.c" "$SHARED/pdfium_callbacks_generated.c" \
        -L"$out_dir" -lpdfium \
        -Wl,-dead_strip \
        -install_name @rpath/libnucleus_pdfium.dylib \
        -o "$out_dir/libnucleus_pdfium.dylib"
    install_name_tool -change ./libpdfium.dylib @loader_path/libpdfium.dylib "$out_dir/libnucleus_pdfium.dylib" 2>/dev/null
    strip -x "$out_dir/libnucleus_pdfium.dylib"
    codesign --force --sign - "$out_dir/libnucleus_pdfium.dylib" 2>/dev/null
}

build_arch arm64 pdfium-mac-arm64 darwin-aarch64
build_arch x86_64 pdfium-mac-x64 darwin-x64

echo "Built per-architecture dylibs:"
ls -lh "$OUTPUT_DIR"/darwin-*/lib*pdfium*.dylib
