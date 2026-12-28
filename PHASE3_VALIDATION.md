# Lumen Phase 3 Validation

## Protocol

Only lightweight static checks are permitted. No local Android build, Gradle resolution, CMake compilation, APK generation, emulator, instrumentation, GPU, or remote workflow dispatch will be performed.

## Actual validation

- `git diff --check` — exit 0
- Source and asset directory/path checks — exit 0
- CMake `../../../../src/cpp` resolved to `/root/lumen-presets/src/cpp` — exit 0
- SHA-256 inventory recorded for all six repository SPIR-V files — exit 0
- Manifest XML parse — exit 0
- Kotlin brace balance and exact native preset ID uniqueness — exit 0
- Legacy Vulkan SurfaceView/SurfaceTexture scan in the integrated UI — no forbidden legacy API found
- CircleCI and GitHub Actions YAML parsing — exit 0
- `ci/lumen_presets_build.sh` Bash syntax check — exit 0
- Confirmed no `pull_request` or `workflow_dispatch` triggers in the GitHub workflow — exit 0
- Handoff document static review — implementation pending final commit
- Final diff audit: working tree contains only intended handoff/recovery edits — exit 0
- Existing automation trigger audit: only tag-only new GitHub workflow and false-default CircleCI parameter — exit 0
- Measure/PostHog/Application manifest preservation scan — exit 0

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
