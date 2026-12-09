#!/bin/bash
# Builds libnucleus_pdfium.so (a JNI forwarder per PDFium function + PdfiumMemory) for the host's
# architecture, next to the bblanchon libpdfium.so it links (a sidecar, found through $ORIGIN).
#
# Prerequisites: a C compiler, a JDK (JAVA_HOME with jni.h), curl (PDFium download).
# Usage: ./build.sh

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SHARED="$SCRIPT_DIR/../shared"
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
    x86_64|amd64) ARCHIVE=pdfium-linux-x64; OUT_DIR="$OUTPUT_DIR/linux-x64" ;;
    aarch64|arm64) ARCHIVE=pdfium-linux-arm64; OUT_DIR="$OUTPUT_DIR/linux-aarch64" ;;
    *) echo "ERROR: unsupported architecture $(uname -m)" >&2; exit 1 ;;
esac
PDFIUM="$(bash "$SHARED/fetch_pdfium.sh" "$ARCHIVE")"
mkdir -p "$OUT_DIR"
cp "$PDFIUM/lib/libpdfium.so" "$OUT_DIR/libpdfium.so"

CC="${CC:-cc}"
OUT="$OUT_DIR/libnucleus_pdfium.so"
"$CC" -shared -fPIC -O2 -std=c11 -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter -Wno-missing-field-initializers \
    -I"$SHARED" -I"$NATIVE_COMMON" -I"$PDFIUM/include" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    "$SHARED/pdfium_jni_generated.c" "$SHARED/pdfium_jni.c" "$SHARED/pdfium_callbacks_generated.c" \
    -L"$OUT_DIR" -lpdfium \
    -Wl,-rpath,'$ORIGIN' -Wl,--no-undefined -Wl,--as-needed \
    -o "$OUT"
strip --strip-unneeded "$OUT" || true
echo "Built $OUT (+ libpdfium.so)"
