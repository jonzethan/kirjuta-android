cmake_minimum_required(VERSION 3.22)
project(kirjuta C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_BUILD_TYPE Release)
set(CMAKE_C_FLAGS_RELEASE   "-O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_RELEASE "-O3 -DNDEBUG")

# Snapdragon 8 Gen 2 ja uuemad: fp16 + dotprod + i8mm (q4_0 kiirtee). Vanematel telefonidel ei käivitu.
set(GGML_CPU_ARM_ARCH "armv8.2-a+fp16+dotprod+i8mm" CACHE STRING "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)

# whisper.cpp alammoodul (commit 482279b + patches/whisper-cpp-abort-callback.patch, vt scripts/fetch-deps.sh)
set(WHISPER_DIR ${CMAKE_SOURCE_DIR}/../../../../vendor/whisper.cpp)
add_subdirectory(${WHISPER_DIR} whisper-build)

add_library(kirjuta SHARED jni.c)
target_link_libraries(kirjuta whisper log android)
