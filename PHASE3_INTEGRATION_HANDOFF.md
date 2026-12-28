# Lumen Phase 3 Integration Handoff

## Completed integration

Phase 3 integrates the standalone Vulkan subsystem into the existing Lumen application without replacing existing presets or renderers.

## Files modified

- `app/build.gradle.kts`: Kotlin/test source sets, shader asset source, no-compress SPIR-V, lifecycle Compose dependency, native target list, and release R8 rules.
- `app/src/main/cpp/CMakeLists.txt`: imports standalone `src/cpp` through `add_subdirectory`.
- `app/proguard-rules.pro`: preserves `com.lumen.viz.ui.VulkanNative` JNI methods.
- `app/src/main/java/com/lumen/viz/model/Themes.kt`: adds four Vulkan preset modes and explicit Vulkan renderer classification.
- `app/src/main/java/com/lumen/viz/ui/VisualizerScreen.kt`: routes one selected mode to `VulkanVisualizerView`, submits raw PCM, handles state failure, and adds preset navigation entries.
- `app/src/main/java/com/lumen/viz/audio/AudioEngine.kt`: exposes atomic newest-block raw PCM snapshots for MIC/internal capture and keeps file/demo out of raw PCM submission.
- `.github/workflows/lumen-presets-build.yml`: tag-only remote APK build.
- `.circleci/config.yml`: explicit parameterized orchestration workflow preserving the historical branch workflow.
- `ci/lumen_presets_build.sh`: tag, provenance, Actions polling, artifact retrieval, signing, verification, and cleanup logic.

## Native build

The effective native target list is `lumen_milkdrop`, `lumen_mic`, and `lumen_vulkan`. The standalone CMake project provides `lumen_vulkan` with Vulkan, Android, log, and z linkage. The application uses arm64-v8a and NDK `27.2.12479018`.

## Preset registration

| UI mode | Display name | Native ID |
|---|---|---|
| NEBULA_TUNNEL | Nebula Tunnel | `vk_nebula_tunnel` |
| LIQUID_FERROFLUID | Liquid Ferrofluid | `vk_liquid_ferrofluid` |
| SYNTHWAVE_HORIZON | Synthwave Horizon | `vk_synthwave_horizon` |
| PARTICLE_OCEAN | Particle Ocean | `vk_particle_ocean` |

The UI is the existing preset chip horizontal row, so all four modes coexist with existing preset ordering and saveable Compose state.

## Audio routing

- Microphone capture: real Oboe float PCM, actual reported sample rate, downmixed in the app for stereo.
- Internal playback capture: real AudioRecord PCM16 samples, actual configured sample rate, downmixed for stereo.
- File playback: no raw PCM is submitted because the existing Android Visualizer waveform is processed 8-bit data.
- Demo/idle: no synthetic PCM is submitted; the Vulkan bridge uses its timed underflow silence policy.
- Native DSP receives empty external bands/spectrum arrays and remains independently responsible for FFT and beat analysis.
- Sensitivity is clamped to `[0,1]` before intensity submission.

## Lifecycle

The existing `VulkanVisualizerView` and `VulkanRenderController` remain responsible for the dedicated SurfaceView, render thread, lifecycle gating, teardown, frame pacing, and native handle ownership. Existing modes compose into separate branches and deactivate/unmount the Vulkan view when another renderer is selected.

## Monitoring preservation

`LumenApplication` retains Measure and PostHog initialization. The manifest retains internet and capture permissions plus the existing embedded credentials, without logging or uploading raw PCM.

## Static validation

Validated statically:

- Git diff and branch state
- Kotlin brace balance and exact preset ID uniqueness
- Android manifest XML parsing
- Gradle/CMake source paths
- CircleCI and GitHub Actions YAML parsing
- Bash syntax
- Workflow trigger exclusions
- Repository shader inventory and SHA-256 values

## Known limitations

- Android framework/Compose compilation was not run locally.
- Native compilation and APK assembly were not run locally.
- Unit tests were not run locally.
- Device lifecycle, Vulkan hardware, and audio responsiveness remain pending.
- No local build or remote build was started.
- The remote build credentials remain external to the repository.

## Remaining compilation risks

Potential Gradle/Compose risks require remote verification:

- AGP source-set Kotlin test discovery
- Compose lifecycle-runtime dependency resolution
- Standalone CMake project integration with the existing Prefab/Oboe setup
- Native shared C++ runtime packaging
- JNI symbol shrinking and shader asset packaging

## Recommended first-build diagnosis

Codex should verify the pushed source, configure `LUMEN_GITHUB_TOKEN` and existing signing variables, then trigger only through the explicit CircleCI parameterized pipeline. The first remote run should be diagnosed in this order: Gradle dependency resolution, Kotlin/Compose compilation, CMake/native targets, unit test results, APK ABI/assets/package, certificate, and only then device tests.
