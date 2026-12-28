cmake_minimum_required(VERSION 3.22.1)

project(lumen_vulkan)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Find dependencies
find_package(Vulkan REQUIRED)

# Android native libraries
add_library(lumen_vulkan
    SHARED
    VulkanPresetRenderer.cpp
    AudioDspProcessor.cpp
)

# Vulkan library
find_library(VULKAN_LIB NAMES vulkan PATHS ${CMAKE_ANDROID_NATIVE_API_DIR}/usr/lib)

target_link_libraries(lumen_vulkan
    ${VULKAN_LIB}
    android
    log
    z
)

# Add include directories
target_include_directories(lumen_vulkan
    PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}
)
