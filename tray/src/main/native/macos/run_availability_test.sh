#!/bin/bash
# Native tray availability, with a stand-in status item and no GUI session required.
set -euo pipefail

cd "$(dirname "$0")"
JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home)}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
clang -fobjc-arc -framework Cocoa -mmacosx-version-min=11.0 \
    -Wall -Wextra -Werror -Wno-unused-parameter \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/darwin" -I../shared \
    test_availability.m -o "$work/test_availability"
"$work/test_availability"
