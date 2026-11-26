#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TOOLCHAIN_ROOT="${PICO_TOOLCHAIN_ROOT:-/Volumes/Cortisol/DevSpace/PicoToolchain}"
SOURCES_DIR="${ENCHRON_NATIVE_SOURCES:-$TOOLCHAIN_ROOT/sources}"
WORK_DIR="${ENCHRON_NDK_WORK:-$TOOLCHAIN_ROOT/ndk-build-arm64}"
PREFIX="$REPO_ROOT/core/native-media/prebuilt/arm64-v8a"
NDK="${ANDROID_NDK_HOME:-$TOOLCHAIN_ROOT/android-sdk/ndk/27.3.13750724}"
HOST_TAG="darwin-x86_64"
LLVM_BIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
SYSROOT="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/sysroot"
API="35"
TARGET="aarch64-linux-android${API}"
JOBS="$(sysctl -n hw.logicalcpu 2>/dev/null || echo 8)"

export CC="$LLVM_BIN/${TARGET}-clang"
export CXX="$LLVM_BIN/${TARGET}-clang++"
export AR="$LLVM_BIN/llvm-ar"
export RANLIB="$LLVM_BIN/llvm-ranlib"
export STRIP="$LLVM_BIN/llvm-strip"
export NM="$LLVM_BIN/llvm-nm"
export LD="$LLVM_BIN/ld.lld"
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig"
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig"

mkdir -p "$WORK_DIR/src" "$WORK_DIR/build" "$PREFIX/lib/pkgconfig" "$PREFIX/include"

cat > "$PREFIX/lib/pkgconfig/zlib.pc" <<EOF
prefix=$SYSROOT/usr
exec_prefix=\${prefix}
libdir=\${exec_prefix}/lib/aarch64-linux-android/$API
includedir=\${prefix}/include

Name: zlib
Description: Android NDK sysroot zlib
Version: 1.3.1
Libs: -lz
Cflags:
EOF

CROSS_INI="$WORK_DIR/android-arm64-cross.ini"
cat > "$CROSS_INI" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
strip = '$STRIP'
pkg-config = '/opt/homebrew/bin/pkg-config'

[built-in options]
c_args = ['-fPIC', '-O2', '-I$PREFIX/include']
cpp_args = ['-fPIC', '-O2', '-I$PREFIX/include']
c_link_args = ['-L$PREFIX/lib']
cpp_link_args = ['-L$PREFIX/lib']

[properties]
pkg_config_libdir = ['$PREFIX/lib/pkgconfig']

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8-a'
endian = 'little'
EOF

extract_if_needed() {
  local archive="$1" dest="$2"
  if [[ ! -d "$dest" ]]; then
    mkdir -p "$dest"
    tar -xf "$archive" -C "$dest" --strip-components=1
  fi
}

CMAKE_COMMON=(
  -G Ninja
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake"
  -DANDROID_ABI=arm64-v8a
  -DANDROID_PLATFORM="android-$API"
  -DCMAKE_BUILD_TYPE=Release
  -DCMAKE_INSTALL_PREFIX="$PREFIX"
  -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  -DBUILD_SHARED_LIBS=OFF
)

echo "=== [1/8] FreeType 2.14.3 ==="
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

echo "=== [2/8] FriBidi 1.0.16 ==="
if [[ ! -f "$PREFIX/lib/libfribidi.a" ]]; then
  extract_if_needed "$SOURCES_DIR/fribidi-1.0.16.tar.xz" "$WORK_DIR/src/fribidi"
  rm -rf "$WORK_DIR/build/fribidi"
  meson setup "$WORK_DIR/build/fribidi" "$WORK_DIR/src/fribidi" \
    --cross-file "$CROSS_INI" \
    --prefix "$PREFIX" \
    --default-library static \
    -Ddocs=false -Dbin=false -Dtests=false
  meson compile -C "$WORK_DIR/build/fribidi" -j "$JOBS"
  meson install -C "$WORK_DIR/build/fribidi"
fi

echo "=== [3/8] HarfBuzz 14.2.0 ==="
if [[ ! -f "$PREFIX/lib/libharfbuzz.a" ]]; then
  extract_if_needed "$SOURCES_DIR/harfbuzz-14.2.0.tar.xz" "$WORK_DIR/src/harfbuzz"
  rm -rf "$WORK_DIR/build/harfbuzz"
  meson setup "$WORK_DIR/build/harfbuzz" "$WORK_DIR/src/harfbuzz" \
    --cross-file "$CROSS_INI" \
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

echo "=== [4/8] libass 0.17.4 ==="
if [[ ! -f "$PREFIX/lib/libass.a" ]]; then
  extract_if_needed "$SOURCES_DIR/libass-0.17.4.tar.xz" "$WORK_DIR/src/libass"
  rm -rf "$WORK_DIR/build/libass"
  mkdir -p "$WORK_DIR/build/libass"
  (
    cd "$WORK_DIR/build/libass"
    CFLAGS="-fPIC -O2 -I$PREFIX/include" \
    LDFLAGS="-L$PREFIX/lib" \
    "$WORK_DIR/src/libass/configure" \
      --host=aarch64-linux-android \
      --prefix="$PREFIX" \
      --disable-shared \
      --enable-static \
      --disable-fontconfig \
      --disable-require-system-font-provider \
      --disable-libunibreak \
      --disable-asm
    make -j"$JOBS" install
  )
fi

echo "=== [5/8] libbluray 1.4.1 + libudfread 1.2.0 ==="
if [[ ! -f "$PREFIX/lib/libbluray.a" ]]; then
  extract_if_needed "$SOURCES_DIR/libbluray-1.4.1.tar.xz" "$WORK_DIR/src/libbluray"
  extract_if_needed "$SOURCES_DIR/libudfread-1.2.0.tar.xz" "$WORK_DIR/src/libudfread"
  rm -rf "$WORK_DIR/src/libbluray/contrib/libudfread"
  cp -R "$WORK_DIR/src/libudfread" "$WORK_DIR/src/libbluray/contrib/libudfread"
  rm -rf "$WORK_DIR/build/libbluray"
  meson setup "$WORK_DIR/build/libbluray" "$WORK_DIR/src/libbluray" \
    --cross-file "$CROSS_INI" \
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

echo "=== [6/8] OpenSSL 3.5.9 ==="
if [[ ! -f "$PREFIX/lib/libssl.a" ]]; then
  extract_if_needed "$SOURCES_DIR/openssl-3.5.9.tar.gz" "$WORK_DIR/src/openssl"
  rm -rf "$WORK_DIR/build/openssl"
  mkdir -p "$WORK_DIR/build/openssl"
  (
    cd "$WORK_DIR/build/openssl"
    ANDROID_NDK_ROOT="$NDK" \
    PATH="$LLVM_BIN:$PATH" \
    "$WORK_DIR/src/openssl/Configure" android-arm64 \
      -D__ANDROID_API__="$API" \
      no-shared no-tests no-ui-console \
      --prefix="$PREFIX" --openssldir="$PREFIX/ssl"
    ANDROID_NDK_ROOT="$NDK" PATH="$LLVM_BIN:$PATH" make -j"$JOBS" build_libs
    ANDROID_NDK_ROOT="$NDK" PATH="$LLVM_BIN:$PATH" make install_dev
  )
fi

echo "=== [7/8] Opus 1.5.2 + libsmb2 6.2 ==="
if [[ ! -f "$PREFIX/lib/libopus.a" ]]; then
  extract_if_needed "$SOURCES_DIR/opus-1.5.2.tar.gz" "$WORK_DIR/src/opus"
  cmake "${CMAKE_COMMON[@]}" \
    -S "$WORK_DIR/src/opus" \
    -B "$WORK_DIR/build/opus" \
    -DOPUS_BUILD_TESTING=OFF \
    -DOPUS_BUILD_PROGRAMS=OFF \
    -DOPUS_BUILD_SHARED_LIBRARY=OFF
  cmake --build "$WORK_DIR/build/opus" --target install --parallel "$JOBS"
fi

if [[ ! -f "$PREFIX/lib/libsmb2.a" ]]; then
  extract_if_needed "$SOURCES_DIR/libsmb2-6.2.tar.gz" "$WORK_DIR/src/libsmb2"
  cmake "${CMAKE_COMMON[@]}" \
    -S "$WORK_DIR/src/libsmb2" \
    -B "$WORK_DIR/build/libsmb2" \
    -DENABLE_EXAMPLES=OFF
  cmake --build "$WORK_DIR/build/libsmb2" --target install --parallel "$JOBS"
fi

echo "=== [8/8] FFmpeg 9.0.1 ==="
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
      --target-os=android \
      --arch=aarch64 \
      --enable-cross-compile \
      --sysroot="$SYSROOT" \
      --cc="$CC" \
      --cxx="$CXX" \
      --ar="$AR" \
      --ranlib="$RANLIB" \
      --strip="$STRIP" \
      --nm="$NM" \
      --pkg-config=/opt/homebrew/bin/pkg-config \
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
      --enable-zlib \
      --enable-openssl
    make -j"$JOBS" install
  )
fi

echo "=== NDK PREBUILT ARCHIVES ==="
ls -lh "$PREFIX/lib"/*.a
