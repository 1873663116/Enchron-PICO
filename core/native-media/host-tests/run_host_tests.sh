#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="$ROOT/../../../.scratch/native-host-tests"
mkdir -p "$BUILD_DIR"
cc -std=c11 -Wall -Wextra -Werror "$ROOT/test_native_media_host.c" -o "$BUILD_DIR/enchron_native_host_tests"
"$BUILD_DIR/enchron_native_host_tests"
