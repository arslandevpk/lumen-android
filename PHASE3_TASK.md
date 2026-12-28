# Lumen Phase 3 Task

- Working directory: `/root/lumen-presets`
- Repository: `arslandevpk/lumen-android`
- Branch: `lumen-presets`
- Starting HEAD: `d259bd72b31018305277ab81dd7a75d3e1e40ca4`
- Application ID: `com.lumen.viz`

## Scope

Integrate the existing standalone Vulkan subsystem into the Lumen Android application without replacing or weakening the existing visualization engines, audio capture, navigation, settings, themes, services, diagnostics, signing identity, or telemetry integrations.

## Architecture requirements

- Register Nebula Tunnel, Liquid Ferrofluid, Synthwave Horizon, and Particle Ocean in the existing preset UI.
- Preserve `VulkanVisualizerView`, `VulkanRenderController`, `VulkanLifecycleStateMachine`, `VulkanAudioBridge`, `VulkanNative`, and `VulkanPreset` as independent Vulkan infrastructure.
- Use existing raw microphone and internal playback PCM capture where available.
- Do not add another capture session or submit synthetic/file-processed samples as raw Vulkan PCM.
- Serialize native calls on the dedicated Vulkan render thread and preserve surface and lifecycle ownership.
- Keep existing Compose, projectM/MilkDrop, Velo, and native microphone behavior independent.

## Build architecture

- Preserve AGP 8.7.3, Kotlin 2.0.21, Java 17, compile/target SDK 35, minimum SDK 31, NDK 27.2.12479018, CMake 3.22.1, and Gradle 8.9.
- Build `lumen_milkdrop`, `lumen_mic`, and `lumen_vulkan` for arm64-v8a.
- Include standalone Kotlin and JUnit sources through Gradle source sets.
- Package repository `assets/vulkan/*.spv` unchanged as APK `assets/vulkan/*.spv`.
- Preserve Measure 0.24.1, the Measure Gradle plugin 0.15.0, PostHog 4.+, and EU ingestion configuration.
- Prepare an tag-only GitHub Actions APK workflow and an explicit, parameterized CircleCI orchestration workflow.

## Acceptance criteria

- All four Vulkan presets are reachable through normal preset navigation and can switch repeatedly with existing engines.
- Gradle, CMake, source sets, assets, native targets, JNI shrinking rules, and Compose dependencies are wired correctly.
- Existing APK version and application ID remain unchanged.
- Six shader binaries remain byte-identical and are verified by CI.
- Static and YAML/XML checks pass.
- The completed branch is pushed only to `lumen-presets`.

## Local restrictions

Do not install Android/NDK/Gradle/CMake toolchains or large dependencies. Do not run Gradle, CMake, APK generation, Android tests, emulators, or GPU services. Remote compilation belongs to GitHub Actions.

## GitHub push authorization

Local commits and pushing only `HEAD:refs/heads/lumen-presets` to `arslandevpk/lumen-android` are explicitly authorized.

## Pending build responsibility

CircleCI and GitHub Actions may be configured, but no build may be started. Codex will independently audit and initiate the remote build.
