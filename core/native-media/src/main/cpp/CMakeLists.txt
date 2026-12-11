cmake_minimum_required(VERSION 3.22.1)
project(enchron_native LANGUAGES C CXX)

set(PREBUILT "${ENCHRON_PREBUILT_DIR}")
set(MOONLIGHT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/vendor/moonlight-common-c")

file(GLOB MOONLIGHT_COMMON_SRCS "${MOONLIGHT_DIR}/common/*.c")
file(GLOB MOONLIGHT_ENET_SRCS "${MOONLIGHT_DIR}/enet/*.c")
list(FILTER MOONLIGHT_ENET_SRCS EXCLUDE REGEX "win32\\.c$")
file(GLOB MOONLIGHT_NANORS_OBL_SRCS "${MOONLIGHT_DIR}/nanors/deps/obl/*.c")
list(FILTER MOONLIGHT_NANORS_OBL_SRCS EXCLUDE REGEX "oblas16(_afft)?\\.c$")

add_library(moonlight_common_c STATIC
    ${MOONLIGHT_COMMON_SRCS}
    ${MOONLIGHT_ENET_SRCS}
    "${MOONLIGHT_DIR}/nanors/rs.c"
    ${MOONLIGHT_NANORS_OBL_SRCS}
)

target_include_directories(moonlight_common_c PUBLIC
    "${MOONLIGHT_DIR}/include"
    "${MOONLIGHT_DIR}/common"
    "${MOONLIGHT_DIR}/enet/include"
    "${MOONLIGHT_DIR}/nanors"
    "${MOONLIGHT_DIR}/nanors/deps"
    "${MOONLIGHT_DIR}/nanors/deps/obl"
    "${PREBUILT}/include"
)

target_compile_definitions(moonlight_common_c PRIVATE
    NDEBUG
    HAS_SOCKLEN_T
    HAS_FCNTL
    HAS_POLL
    HAS_GETADDRINFO
    HAS_GETNAMEINFO
    HAS_INET_PTON
    HAS_INET_NTOP
    HAS_MSGHDR_FLAGS
)

target_compile_options(moonlight_common_c PRIVATE -fPIC -O2 -Wno-everything)

add_library(enchron_bluray_vendor STATIC
    vendor/BluRayDiscBridge.c
)

target_include_directories(enchron_bluray_vendor PUBLIC
    "${CMAKE_CURRENT_SOURCE_DIR}/vendor"
    "${PREBUILT}/include"
)

target_compile_options(enchron_bluray_vendor PRIVATE -fPIC -O2 -Wno-everything)

add_library(enchron_native SHARED
    enchron_strbuf.c
    enchron_ffmpeg_core.c
    enchron_subtitle_core.c
    enchron_native_jni.c
    enchron_ffmpeg_jni.c
    enchron_subtitle_jni.c
    enchron_bluray_jni.c
    enchron_smb2_jni.c
    enchron_moonlight_jni.c
)

target_include_directories(enchron_native PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${CMAKE_CURRENT_SOURCE_DIR}/vendor"
    "${PREBUILT}/include"
    "${PREBUILT}/include/freetype2"
    "${PREBUILT}/include/opus"
    "${MOONLIGHT_DIR}/include"
)

target_compile_options(enchron_native PRIVATE -fPIC -O2 -Wall)
target_link_options(enchron_native PRIVATE -Wl,-Bsymbolic)

target_link_libraries(enchron_native
    moonlight_common_c
    enchron_bluray_vendor
    "${PREBUILT}/lib/libavformat.a"
    "${PREBUILT}/lib/libavcodec.a"
    "${PREBUILT}/lib/libswresample.a"
    "${PREBUILT}/lib/libavutil.a"
    "${PREBUILT}/lib/libass.a"
    "${PREBUILT}/lib/libharfbuzz.a"
    "${PREBUILT}/lib/libfreetype.a"
    "${PREBUILT}/lib/libfribidi.a"
    "${PREBUILT}/lib/libbluray.a"
    "${PREBUILT}/lib/libsmb2.a"
    "${PREBUILT}/lib/libssl.a"
    "${PREBUILT}/lib/libcrypto.a"
    "${PREBUILT}/lib/libopus.a"
    z
    m
    log
    android
)
