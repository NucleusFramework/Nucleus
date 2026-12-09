#!/bin/bash
# Builds libnucleus_pdf.a (the NucleusPdf C API) for iosArm64 and iosSimulatorArm64 and stages
# it beside PDFium's static libpdfium.a, in <output>/<konan target>/. The pdf-compose cinterop
# packs both into the klib, so iOS consumers link nothing themselves.
#
# bblanchon ships Apple platforms as dylibs only, which a klib cannot carry:
# NucleusFramework/pdfium-binaries builds the same release with build_type=static.
#
# Prerequisites: Xcode (iphoneos + iphonesimulator SDKs), curl.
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

build_target() {
    local konan="$1" sdk="$2" triple="$3" triplet="$4"
    local out="$OUTPUT_DIR/$konan"
    rm -rf "$out"
    mkdir -p "$out"
    xcrun --sdk "$sdk" clang -target "$triple" -std=c11 -O2 -fvisibility=hidden -c \
        -Wall -Wextra -Wno-unused-parameter \
        -I"$SHARED" -I"$PDFIUM_ROOT/include" \
        "$SHARED/nucleus_pdf.c" -o "$out/nucleus_pdf.o"
    xcrun --sdk "$sdk" ar rcs "$out/libnucleus_pdf.a" "$out/nucleus_pdf.o"
    rm "$out/nucleus_pdf.o"
    cp "$PDFIUM_ROOT/lib/$triplet/libpdfium.a" "$out/libpdfium.a"
}

build_target ios_arm64 iphoneos arm64-apple-ios14.0 ios-arm64
build_target ios_simulator_arm64 iphonesimulator arm64-apple-ios14.0-simulator ios-simulator-arm64

echo "Built:"
ls -lh "$OUTPUT_DIR"/*/lib*.a
