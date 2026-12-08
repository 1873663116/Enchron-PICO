cmake_minimum_required(VERSION 3.22.1)
project(enchron_native_host_tests LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

set(HOST_PREBUILT "${ENCHRON_HOST_PREBUILT_DIR}")
if(NOT HOST_PREBUILT)
    set(HOST_PREBUILT "/Volumes/Cortisol/DevSpace/PicoToolchain/host-build-arm64")
endif()

set(CPP_SRC "${CMAKE_CURRENT_SOURCE_DIR}/../src/main/cpp")

add_library(enchron_bluray_host STATIC
    "${CPP_SRC}/vendor/BluRayDiscBridge.c"
)
target_include_directories(enchron_bluray_host PUBLIC
    "${CPP_SRC}/vendor"
    "${HOST_PREBUILT}/include"
)
target_compile_options(enchron_bluray_host PRIVATE -O2 -Wno-everything)

add_library(enchron_media_core_host STATIC
    "${CPP_SRC}/enchron_strbuf.c"
    "${CPP_SRC}/enchron_ffmpeg_core.c"
    "${CPP_SRC}/enchron_subtitle_core.c"
)
target_include_directories(enchron_media_core_host PUBLIC
    "${CPP_SRC}"
    "${CPP_SRC}/vendor"
    "${HOST_PREBUILT}/include"
    "${HOST_PREBUILT}/include/freetype2"
)
target_compile_options(enchron_media_core_host PRIVATE -O2 -Wall -Wextra)

add_executable(enchron_native_host_tests
    "${CMAKE_CURRENT_SOURCE_DIR}/test_native_media_host.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/bluray_host_helpers.c"
)
target_include_directories(enchron_native_host_tests PRIVATE
    "${CPP_SRC}"
    "${CPP_SRC}/vendor"
    "${HOST_PREBUILT}/include"
    "${HOST_PREBUILT}/include/freetype2"
)
target_compile_options(enchron_native_host_tests PRIVATE -O2 -Wall -Wextra)

set(HOST_LIBS
    enchron_media_core_host
    enchron_bluray_host
    "${HOST_PREBUILT}/lib/libavformat.a"
    "${HOST_PREBUILT}/lib/libavcodec.a"
    "${HOST_PREBUILT}/lib/libswresample.a"
    "${HOST_PREBUILT}/lib/libavutil.a"
    "${HOST_PREBUILT}/lib/libass.a"
    "${HOST_PREBUILT}/lib/libharfbuzz.a"
    "${HOST_PREBUILT}/lib/libfreetype.a"
    "${HOST_PREBUILT}/lib/libfribidi.a"
    "${HOST_PREBUILT}/lib/libbluray.a"
)
if(EXISTS "${HOST_PREBUILT}/lib/libudfread.a")
    list(APPEND HOST_LIBS "${HOST_PREBUILT}/lib/libudfread.a")
endif()

target_link_libraries(enchron_native_host_tests PRIVATE
    ${HOST_LIBS}
    z
    m
    pthread
    c++
)
if(APPLE)
    target_link_libraries(enchron_native_host_tests PRIVATE
        iconv
        "-framework CoreFoundation"
        "-framework DiskArbitration"
    )
endif()

add_executable(enchron_native_host_bench
    "${CMAKE_CURRENT_SOURCE_DIR}/bench_native_media_host.c"
)
target_include_directories(enchron_native_host_bench PRIVATE
    "${CPP_SRC}"
    "${CPP_SRC}/vendor"
    "${HOST_PREBUILT}/include"
    "${HOST_PREBUILT}/include/freetype2"
)
target_compile_options(enchron_native_host_bench PRIVATE -O2 -Wall -Wextra)
target_link_libraries(enchron_native_host_bench PRIVATE
    ${HOST_LIBS}
    z
    m
    pthread
    c++
)
if(APPLE)
    target_link_libraries(enchron_native_host_bench PRIVATE
        iconv
        "-framework CoreFoundation"
        "-framework DiskArbitration"
    )
endif()
