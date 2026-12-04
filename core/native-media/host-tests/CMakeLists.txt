cmake_minimum_required(VERSION 3.22)
project(enchron_native_host_tests C)

set(CMAKE_C_STANDARD 11)
add_executable(enchron_native_host_tests test_native_media_host.c)
enable_testing()
add_test(NAME enchron_native_host_tests COMMAND enchron_native_host_tests)
