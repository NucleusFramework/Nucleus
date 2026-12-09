#!/bin/bash
# Downloads and unpacks one bblanchon/pdfium-binaries archive (the release pinned in
# pdfium.version) and prints the directory it was unpacked into.
#
# Usage: fetch_pdfium.sh <archive>     e.g. fetch_pdfium.sh pdfium-mac-arm64
# The archives are cached under <module>/build/pdfium/<build>/, so a rebuild downloads nothing.
# PDFIUM_BASE_URL overrides the release URL (a mirror); the archive name is appended to it.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ARCHIVE="$1"
VERSION="$(tr -d '[:space:]' < "$SCRIPT_DIR/pdfium.version")"
BUILD="${VERSION##*/}"
BASE_URL="${PDFIUM_BASE_URL:-https://github.com/bblanchon/pdfium-binaries/releases/download/$VERSION}"
CACHE_DIR="$SCRIPT_DIR/../../../../build/pdfium/$BUILD"
DEST="$CACHE_DIR/$ARCHIVE"

if [ ! -f "$DEST/.complete" ]; then
    mkdir -p "$CACHE_DIR"
    rm -rf "$DEST" "$DEST.tgz"
    curl --fail --silent --show-error --location --retry 3 -o "$DEST.tgz" "$BASE_URL/$ARCHIVE.tgz" >&2
    mkdir -p "$DEST"
    tar -xzf "$DEST.tgz" -C "$DEST"
    rm -f "$DEST.tgz"
    touch "$DEST/.complete"
fi
cd "$DEST" && pwd
