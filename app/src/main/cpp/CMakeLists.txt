cmake_minimum_required(VERSION 3.22.1)
project(LumenMilkdrop LANGUAGES C CXX)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(ENABLE_SYSTEM_PROJECTM_EVAL OFF CACHE BOOL "" FORCE)
set(ENABLE_PLAYLIST OFF CACHE BOOL "" FORCE)
set(ENABLE_INSTALL OFF CACHE BOOL "" FORCE)
# Keep the existing projectM binary directory and all engine options.
if(DEFINED ENV{LUMEN_CCACHE} AND EXISTS "$ENV{LUMEN_CCACHE}")
    set(CMAKE_C_COMPILER_LAUNCHER "$ENV{LUMEN_CCACHE}")
    set(CMAKE_CXX_COMPILER_LAUNCHER "$ENV{LUMEN_CCACHE}")
endif()
add_subdirectory(
    ../../../../third_party/projectM
    ${CMAKE_BINARY_DIR}/_deps/projectm_upstream-build
)

add_library(lumen_milkdrop SHARED MilkdropBridge.cpp)
# System.loadLibrary uses this name in every build variant.
set_target_properties(lumen_milkdrop PROPERTIES DEBUG_POSTFIX "")
target_compile_features(lumen_milkdrop PRIVATE cxx_std_17)
target_link_libraries(lumen_milkdrop PRIVATE projectM GLESv3 log)

find_package(oboe REQUIRED CONFIG)
add_library(lumen_mic SHARED MicrophoneBridge.cpp)
set_target_properties(lumen_mic PROPERTIES DEBUG_POSTFIX "")
target_compile_features(lumen_mic PRIVATE cxx_std_17)
target_link_libraries(lumen_mic PRIVATE oboe::oboe)

# Integrate the standalone Vulkan renderer, DSP, and JNI implementation.
add_subdirectory(
    ../../../../src/cpp
    ${CMAKE_BINARY_DIR}/lumen_vulkan
)
# Keep the filename identical to System.loadLibrary across projectM debug builds.
set_target_properties(lumen_vulkan PROPERTIES DEBUG_POSTFIX "")
