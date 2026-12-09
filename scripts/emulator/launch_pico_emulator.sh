#!/usr/bin/env bash
set -euo pipefail

TOOLCHAIN_ROOT="${PICO_TOOLCHAIN_ROOT:-/Volumes/Cortisol/DevSpace/PicoToolchain}"
source "$TOOLCHAIN_ROOT/env.sh"

TARGET="${PICO_EMULATOR_TARGET:-auto}"
EXTRA_ARGS=()
for arg in "$@"; do
    case "$arg" in
        --local)
            TARGET="local"
            ;;
        --remote)
            TARGET="remote"
            ;;
        *)
            EXTRA_ARGS+=("$arg")
            ;;
    esac
done

if [[ "$TARGET" != "local" ]] && command -v pico-remote-emu >/dev/null 2>&1; then
    exec pico-remote-emu --target "$TARGET" start
fi

EMU="$PICO_HOME/6.3/emulator"
AVD="${PICO_AVD:-Pico_Emulator_6_3}"
export VULKAN_SEQ_NO_CHECK="1"

export DYLD_LIBRARY_PATH="$EMU/lib64/gles_angle:$EMU/lib64:$EMU/lib64/qt/lib:$EMU/qemu/darwin-aarch64"
export QT_QPA_PLATFORM_PLUGIN_PATH="$EMU/lib64/qt/plugins/platforms"
export ANDROID_EMULATOR_LAUNCHER_DIR="$EMU"
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.pico/avd}"
export ANDROID_SDK_ROOT="$EMU/system-images"
export ANDROID_HOME="$EMU/system-images"
export ANDROID_EGL_LIB="$EMU/lib64/gles_angle/libEGL.dylib"
export ANDROID_GLESv2_LIB="$EMU/lib64/gles_angle/libGLESv2.dylib"

exec "$EMU/qemu/darwin-aarch64/PICO Emulator.app/Contents/MacOS/qemu-system-aarch64" \
    -avd "$AVD" \
    -gpu angle_indirect \
    -sysdir "$EMU/system-images/system-images" \
    ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}
