# Lumen MilkDrop dependency lock

- projectM-visualizer/projectm v4.1.8 at 4967dc003e5206d7df3ff447287f7609c47d2343
- vendor/projectm-eval at e8c311e86f4d8c082e96e02b6a33525034eee6d4

The Android build uses ordinary tracked source files under projectM, including
the upstream HLSL parser, GLM, SOIL2, EEL evaluator and licenses. The upstream
idle fallback is part of the library. No sample preset collection is installed.
The app bridge and configuration remain under app/src/main/cpp.

## Updating

Use a separate temporary checkout of the reviewed projectM commit and its
recursive submodules. Verify the evaluator gitlink. Copy the root build files,
licenses, cmake, src/api, src/libprojectM, vendor and CMake entry points for
presets, playlist and SDL. In vendor/projectm-eval include the build files,
licenses, cmake, projectm-eval and ns-eel2-shim. Exclude Git metadata.
Review newly required inputs, compare against local patches and update both
revision IDs here. Record future engine changes as separate commits inside
this tree. Never update dependencies from the build itself.

Run the tag build through CircleCI. Check cold and warm compiler statistics,
then test Reflections and an imported Milk preset with the same audio input
and settings on device before accepting a runtime change.
