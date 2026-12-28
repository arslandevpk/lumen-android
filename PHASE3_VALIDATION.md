# Lumen Phase 3 Validation

## Protocol

Only lightweight static checks are permitted. No local Android build, Gradle resolution, CMake compilation, APK generation, emulator, instrumentation, GPU, or remote workflow dispatch will be performed.

## Actual validation

No implementation validation commands have run yet.

## Static checks planned

- Git status, branch, HEAD, diff, and diff check
- Kotlin package/import and preset consistency
- JNI export/signature comparison
- Gradle source-set and CMake relative-path checks
- Shader presence and SHA-256 integrity
- Manifest XML parsing
- Measure/PostHog preservation
- YAML parsing and workflow trigger review
- Secret and temporary-file scan
- Shell syntax where applicable

## Outstanding remote verification

- Android framework and Compose compilation
- Existing and imported JVM unit tests
- Pinned NDK/CMake native build
- ARM64 APK assembly
- APK package, ABI, assets, native library, and ELF/JNI checks
- Signature and certificate verification
- Android lifecycle and hardware Vulkan runtime tests
