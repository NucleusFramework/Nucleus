#!/bin/bash
# Stages PDFium's static libpdfium.a for iosArm64 and iosSimulatorArm64 in
# <output>/<konan target>/. The pdfium cinterop packs it into the klib, so iOS consumers link
# nothing themselves; the generated declarations (src/directMain/generated) reach its symbols
# through @SymbolName, with no C code of ours in between.
#
# bblanchon ships Apple platforms as dylibs only, which a klib cannot carry:
# NucleusFramework/pdfium-binaries builds the same release with build_type=static.
#
# Prerequisites: curl.
# Usage: ./build.sh <output dir>

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SHARED="$SCRIPT_DIR/../shared"
OUTPUT_DIR="$1"
VERSION="$(tr -d '[:space:]' < "$SHARED/pdfium.version")"
BUILD="${VERSION##*/}"
ARCHIVE="pdfium-ios-static-$BUILD"

PDFIUM_ROOT="$(PDFIUM_BASE_URL="https://github.com/NucleusFramework/pdfium-binaries/releases/download/ios-static-$BUILD" \
    bash "$SHARED/fetch_pdfium.sh" "$ARCHIVE")/$ARCHIVE"

stage() {
    local konan="$1" triplet="$2"
    rm -rf "${OUTPUT_DIR:?}/$konan"
    mkdir -p "$OUTPUT_DIR/$konan"
    cp "$PDFIUM_ROOT/lib/$triplet/libpdfium.a" "$OUTPUT_DIR/$konan/libpdfium.a"
}

stage ios_arm64 ios-arm64
stage ios_simulator_arm64 ios-simulator-arm64

echo "Staged:"
ls -lh "$OUTPUT_DIR"/*/libpdfium.a
