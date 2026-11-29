# Native Opus for RiderLink (spec B2, ticket 18): libopus 1.5.2 (BSD licence, see assets/opus/COPYING)
# behind a small JNI wrapper. The libopus source is downloaded at build time from xiph.org and checked
# against its published SHA-256, so no third-party source lives in the repo.
cmake_minimum_required(VERSION 3.22.1)
project(riderlink_opus C)

include(FetchContent)

set(OPUS_BUILD_SHARED_LIBRARY OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
# Float build: arm64 has an FPU and NEON; the fixed-point build needs assembly the CMake build lacks.
set(OPUS_FIXED_POINT OFF CACHE BOOL "" FORCE)
# No deep-learning extras (DRED, OSCE): not needed, and they add megabytes of model weights.
set(OPUS_DRED OFF CACHE BOOL "" FORCE)
set(OPUS_OSCE OFF CACHE BOOL "" FORCE)

FetchContent_Declare(
    opus
    URL https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz
    URL_HASH SHA256=65c1d2f78b9f2fb20082c38cbe47c951ad5839345876e46941612ee87f9a7ce1
)
FetchContent_MakeAvailable(opus)

add_library(riderlink_opus SHARED riderlink_opus_jni.c)
target_link_libraries(riderlink_opus PRIVATE opus m)
target_compile_options(riderlink_opus PRIVATE -O2 -Wall)
# 16 KB pages: required for Android 15+ devices that use them.
target_link_options(riderlink_opus PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)
