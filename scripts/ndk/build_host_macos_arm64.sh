#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TOOLCHAIN_ROOT="${PICO_TOOLCHAIN_ROOT:-/Volumes/Cortisol/DevSpace/PicoToolchain}"
SOURCES_DIR="${ENCHRON_NATIVE_SOURCES:-$TOOLCHAIN_ROOT/sources}"
PREFIX="${ENCHRON_HOST_BUILD_ROOT:-$TOOLCHAIN_ROOT/host-build-arm64}"
WORK_DIR="$PREFIX/.work"
JOBS="$(sysctl -n hw.logicalcpu 2>/dev/null || echo 8)"

export CC="/usr/bin/clang"
export CXX="/usr/bin/clang++"
export AR="/usr/bin/ar"
export RANLIB="/usr/bin/ranlib"
export PKG_CONFIG="/opt/homebrew/bin/pkg-config"
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig"
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig"

mkdir -p "$WORK_DIR/src" "$WORK_DIR/build" "$PREFIX/lib/pkgconfig" "$PREFIX/include"

SDKROOT="$(xcrun --show-sdk-path)"
cat > "$PREFIX/lib/pkgconfig/zlib.pc" <<EOF
prefix=$SDKROOT/usr
exec_prefix=\${prefix}
libdir=\${exec_prefix}/lib
includedir=\${prefix}/include

Name: zlib
Description: macOS SDK zlib
Version: 1.2.12
Libs: -lz
Cflags:
EOF

extract_if_needed() {
  local archive="$1" dest="$2"
  if [[ ! -d "$dest" ]]; then
    mkdir -p "$dest"
    tar -xf "$archive" -C "$dest" --strip-components=1
  fi
}

NATIVE_INI="$WORK_DIR/macos-arm64-native.ini"
cat > "$NATIVE_INI" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
pkg-config = '$PKG_CONFIG'

[built-in options]
c_args = ['-fPIC', '-O2', '-I$PREFIX/include']
cpp_args = ['-fPIC', '-O2', '-I$PREFIX/include']
c_link_args = ['-L$PREFIX/lib']
cpp_link_args = ['-L$PREFIX/lib']

[properties]
pkg_config_libdir = ['$PREFIX/lib/pkgconfig']
EOF

CMAKE_COMMON=(
  -G Ninja
  -DCMAKE_BUILD_TYPE=Release
  -DCMAKE_INSTALL_PREFIX="$PREFIX"
  -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  -DBUILD_SHARED_LIBS=OFF
  -DCMAKE_C_COMPILER="$CC"
  -DCMAKE_CXX_COMPILER="$CXX"
  -DCMAKE_OSX_ARCHITECTURES=arm64
)

echo "=== [1/6] FreeType 2.14.3 (host macOS arm64) ==="
if [[ ! -f "$PREFIX/lib/libfreetype.a" ]]; then
  extract_if_needed "$SOURCES_DIR/freetype-2.14.3.tar.xz" "$WORK_DIR/src/freetype"
  cmake "${CMAKE_COMMON[@]}" \
    -S "$WORK_DIR/src/freetype" \
    -B "$WORK_DIR/build/freetype" \
    -DFT_DISABLE_BROTLI=TRUE \
    -DFT_DISABLE_BZIP2=TRUE \
    -DFT_DISABLE_HARFBUZZ=TRUE \
    -DFT_DISABLE_PNG=TRUE \
    -DFT_DISABLE_ZLIB=FALSE
  cmake --build "$WORK_DIR/build/freetype" --target install --parallel "$JOBS"
fi

echo "=== [2/6] FriBidi 1.0.16 (host macOS arm64) ==="
if [[ ! -f "$PREFIX/lib/libfribidi.a" ]]; then
  extract_if_needed "$SOURCES_DIR/fribidi-1.0.16.tar.xz" "$WORK_DIR/src/fribidi"
  rm -rf "$WORK_DIR/build/fribidi"
  meson setup "$WORK_DIR/build/fribidi" "$WORK_DIR/src/fribidi" \
    --native-file "$NATIVE_INI" \
    --prefix "$PREFIX" \
    --default-library static \
    -Ddocs=false -Dbin=false -Dtests=false
  meson compile -C "$WORK_DIR/build/fribidi" -j "$JOBS"
  meson install -C "$WORK_DIR/build/fribidi"
fi

echo "=== [3/6] HarfBuzz 14.2.0 (host macOS arm64) ==="
if [[ ! -f "$PREFIX/lib/libharfbuzz.a" ]]; then
  extract_if_needed "$SOURCES_DIR/harfbuzz-14.2.0.tar.xz" "$WORK_DIR/src/harfbuzz"
  rm -rf "$WORK_DIR/build/harfbuzz"
  meson setup "$WORK_DIR/build/harfbuzz" "$WORK_DIR/src/harfbuzz" \
    --native-file "$NATIVE_INI" \
    --prefix "$PREFIX" \
    --default-library static \
    -Dfreetype=enabled \
    -Dcoretext=disabled \
    -Dglib=disabled \
    -Dgobject=disabled \
    -Dcairo=disabled \
    -Dicu=disabled \
    -Dgraphite=disabled \
    -Dtests=disabled \
    -Dutilities=disabled \
    -Ddocs=disabled \
    -Dintrospection=disabled
  meson compile -C "$WORK_DIR/build/harfbuzz" -j "$JOBS"
  meson install -C "$WORK_DIR/build/harfbuzz"
fi

echo "=== [4/6] libass 0.17.4 (host macOS arm64) ==="
if [[ ! -f "$PREFIX/lib/libass.a" ]]; then
  extract_if_needed "$SOURCES_DIR/libass-0.17.4.tar.xz" "$WORK_DIR/src/libass"
  rm -rf "$WORK_DIR/build/libass"
  mkdir -p "$WORK_DIR/build/libass"
  (
    cd "$WORK_DIR/build/libass"
    CFLAGS="-fPIC -O2 -I$PREFIX/include" \
    LDFLAGS="-L$PREFIX/lib" \
    "$WORK_DIR/src/libass/configure" \
      --prefix="$PREFIX" \
      --disable-shared \
      --enable-static \
      --disable-fontconfig \
      --disable-coretext \
      --disable-require-system-font-provider \
      --disable-libunibreak \
      --disable-asm
    make -j"$JOBS" install
  )
fi

echo "=== [5/6] libbluray 1.4.1 + libudfread 1.2.0 (host macOS arm64) ==="
if [[ ! -f "$PREFIX/lib/libbluray.a" ]]; then
  extract_if_needed "$SOURCES_DIR/libbluray-1.4.1.tar.xz" "$WORK_DIR/src/libbluray"
  extract_if_needed "$SOURCES_DIR/libudfread-1.2.0.tar.xz" "$WORK_DIR/src/libudfread"
  rm -rf "$WORK_DIR/src/libbluray/contrib/libudfread"
  cp -R "$WORK_DIR/src/libudfread" "$WORK_DIR/src/libbluray/contrib/libudfread"
  rm -rf "$WORK_DIR/build/libbluray"
  meson setup "$WORK_DIR/build/libbluray" "$WORK_DIR/src/libbluray" \
    --native-file "$NATIVE_INI" \
    --prefix "$PREFIX" \
    --wrap-mode=forcefallback \
    -Ddefault_library=static \
    -Dbdj_jar=disabled \
    -Denable_tools=false \
    -Denable_examples=false \
    -Denable_devtools=false \
    -Dfreetype=disabled \
    -Dfontconfig=disabled \
    -Dlibxml2=disabled \
    -Dembed_udfread=true
  meson compile -C "$WORK_DIR/build/libbluray" -j "$JOBS"
  meson install -C "$WORK_DIR/build/libbluray"
  if [[ -f "$WORK_DIR/build/libbluray/contrib/libudfread/src/libudfread.a" ]]; then
    cp "$WORK_DIR/build/libbluray/contrib/libudfread/src/libudfread.a" "$PREFIX/lib/"
  fi
fi

echo "=== [6/6] FFmpeg 9.0.1 (host macOS arm64) ==="
if [[ ! -f "$PREFIX/lib/libavformat.a" ]]; then
  extract_if_needed "$SOURCES_DIR/ffmpeg-9.0.1.tar.xz" "$WORK_DIR/src/ffmpeg"
  if [[ ! -f "$WORK_DIR/src/ffmpeg/.enchron-patched" ]]; then
    patch -d "$WORK_DIR/src/ffmpeg" -p1 < "$REPO_ROOT/scripts/ndk/0001-mov-preserve-apple-apac-dapa.patch"
    touch "$WORK_DIR/src/ffmpeg/.enchron-patched"
  fi
  rm -rf "$WORK_DIR/build/ffmpeg"
  mkdir -p "$WORK_DIR/build/ffmpeg"
  (
    cd "$WORK_DIR/build/ffmpeg"
    "$WORK_DIR/src/ffmpeg/configure" \
      --prefix="$PREFIX" \
      --cc="$CC" \
      --cxx="$CXX" \
      --ar="$AR" \
      --ranlib="$RANLIB" \
      --pkg-config="$PKG_CONFIG" \
      --pkg-config-flags="--static" \
      --extra-cflags="-fPIC -O2 -I$PREFIX/include" \
      --extra-ldflags="-L$PREFIX/lib" \
      --enable-static \
      --disable-shared \
      --enable-pic \
      --disable-programs \
      --disable-doc \
      --disable-avdevice \
      --disable-avfilter \
      --disable-encoders \
      --disable-hwaccels \
      --disable-muxers \
      --disable-swscale \
      --disable-autodetect \
      --disable-iconv \
      --enable-zlib
    make -j"$JOBS" install
  )
fi

echo "=== HOST MACOS ARM64 ARCHIVES ==="
ls -lh "$PREFIX/lib"/*.a
