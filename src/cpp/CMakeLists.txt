cmake_minimum_required(VERSION 3.22.1)

project(lumen_vulkan)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Android native library
add_library(lumen_vulkan
    SHARED
    VulkanPresetRenderer.cpp
    Hyperspace.cpp
    AudioDspProcessor.cpp
)

target_link_libraries(lumen_vulkan
    vulkan
    android
    log
    z
)

target_include_directories(lumen_vulkan
    PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}
)
