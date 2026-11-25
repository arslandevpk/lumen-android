cmake_minimum_required(VERSION 3.22.1)
project(LumenMilkdrop LANGUAGES C CXX)

include(FetchContent)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(ENABLE_SYSTEM_PROJECTM_EVAL OFF CACHE BOOL "" FORCE)
set(ENABLE_PLAYLIST OFF CACHE BOOL "" FORCE)
set(ENABLE_INSTALL OFF CACHE BOOL "" FORCE)
FetchContent_Declare(projectm_upstream
    GIT_REPOSITORY https://github.com/projectM-visualizer/projectm.git
    GIT_TAG v4.1.8
    GIT_SHALLOW TRUE
    GIT_SUBMODULES_RECURSE TRUE
)
FetchContent_MakeAvailable(projectm_upstream)

add_library(lumen_milkdrop SHARED MilkdropBridge.cpp)
# Android Gradle Plugin packages shared libraries from its ABI-specific output directory.
if(ANDROID AND CMAKE_LIBRARY_OUTPUT_DIRECTORY)
    set_target_properties(lumen_milkdrop PROPERTIES
        LIBRARY_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
    )
endif()
target_compile_features(lumen_milkdrop PRIVATE cxx_std_17)
target_link_libraries(lumen_milkdrop PRIVATE projectM GLESv3 log)
