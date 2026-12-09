#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$ROOT/../../.." && pwd)"
TOOLCHAIN_ROOT="${PICO_TOOLCHAIN_ROOT:-/Volumes/Cortisol/DevSpace/PicoToolchain}"
HOST_PREBUILT="${ENCHRON_HOST_BUILD_ROOT:-$TOOLCHAIN_ROOT/host-build-arm64}"
BUILD_DIR="$REPO_ROOT/.scratch/native-host-tests"
JUNIT_OUT="$BUILD_DIR/junit.xml"

if [[ ! -f "$HOST_PREBUILT/lib/libavformat.a" || ! -f "$HOST_PREBUILT/lib/libass.a" || ! -f "$HOST_PREBUILT/lib/libbluray.a" ]]; then
  bash "$REPO_ROOT/scripts/ndk/build_host_macos_arm64.sh"
fi

mkdir -p "$BUILD_DIR"
if [[ ! -f "$BUILD_DIR/cmake-build/build.ninja" || "$ROOT/CMakeLists.txt" -nt "$BUILD_DIR/cmake-build/build.ninja" ]]; then
  cmake -G Ninja \
    -S "$ROOT" \
    -B "$BUILD_DIR/cmake-build" \
    -DENCHRON_HOST_PREBUILT_DIR="$HOST_PREBUILT" \
    -DCMAKE_BUILD_TYPE=Release >/dev/null
fi
cmake --build "$BUILD_DIR/cmake-build" --parallel >/dev/null
"$BUILD_DIR/cmake-build/enchron_native_host_tests" "$JUNIT_OUT"
