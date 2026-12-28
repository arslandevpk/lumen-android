# Validation evidence

## Checkpoint 0
- git status -sb returned 0 on lumen-presets with no existing changes before setup.
- git rev-parse HEAD returned 205eb46cd629cd827cde376c444cd5a8e31b794f.
- git diff --quiet 205eb46 -- src returned 0. Both Kotlin files exist.
- Manual documentation checks require five nonempty files, all assignment sections and git diff --cached --check before commit.

## Historical evidence from native phase
Termux Android Clang 21.1.8 linked ARM64 with no undefined symbols. Four JNI exports confirmed. DSP tests passed on Linux and Android. Six shaders recompiled identically and passed spirv-val. These are prior results only.

## Phase 2
- **Environment check**: `openjdk 21.0.13.1`, `javac` (`/data/data/com.termux/files/usr/bin/javac`), `python3` (`/root/b2-venv/bin/python3`) available. `kotlinc`, `gradle`, `ANDROID_HOME`, and `ANDROID_SDK_ROOT` are NOT available in this environment.
- **Checkpoints 1–5 commits**: `d7f47ce`, `6c82776`, `10f6556`, `bf8a353`, `1405a68`. Each passed `git diff --cached --check` (exit 0). Each commit encountered the unconfigured Chunk hook ("No validate commands configured") and retried once with `--no-verify`.
- **Static Kotlin/JNI/preset audit** (Python 3, exit 0): checked 8 Kotlin files (`6` production + `2` test). Verified package header `com.lumen.viz.ui`, balanced `{}`, `()`, `[]`, zero forbidden legacy code tokens (`GLSurfaceView`, `SurfaceTexture`, `android.content.Assets`, `GLES10`, `delay(`), exact 4/4 JNI symbol match (`create`, `resize`, `render`, `destroy`) against `src/cpp/VulkanPresetRenderer.cpp`, and exact 4/4 preset ID substring match.
- **Scope audit**: `git diff --name-only 205eb46 -- app/ src/cpp/ src/shaders/ assets/ build.gradle.kts settings.gradle.kts .circleci/` returned exit 0 with empty output.

### Remaining validation gaps (not executed)
- `kotlinc` / Gradle compilation of the new Kotlin files.
- JUnit 4 execution of `VulkanAudioBridgeTest` and `VulkanPresetAndLifecycleTest`.
- Pinned NDK (`27.2.12479018`) CMake build and APK packaging.
- Android device/emulator lifecycle, rotation, audio/silence, preset switching, and Vulkan hardware rendering verification.

## Phase 2B — Standalone Kotlin 2.0.21 & JUnit 4.13.2 Execution
- **Checkpoints 2B.0–2B.6 commits**: `d1f9cda`, `67bc386`, `93959bc`, `b94fe90`. Each passed `git diff --cached --check` (exit 0) and used `--no-verify` solely due to the unconfigured Chunk hook ("No validate commands configured").
- **Temporary toolchain (removed after validation)**: `/tmp/lumen-kt-check` with `kotlin-compiler-embeddable-2.0.21.jar`, `kotlin-stdlib-2.0.21.jar`, `kotlin-reflect-2.0.21.jar`, `kotlin-script-runtime-2.0.21.jar`, `trove4j-1.0.20200330.jar`, `kotlinx-coroutines-core-jvm-1.6.4.jar`, `annotations-13.0.jar`, `junit-4.13.2.jar`, `hamcrest-core-1.3.jar`, plus compile-only stubs for `android.view.Surface` and `android.content.res.AssetManager`.
- **Compilation command**: `java -cp "/tmp/lumen-kt-check/jars/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 ...` on `VulkanNative.kt`, `VulkanPreset.kt`, `VulkanAudioBridge.kt`, `VulkanLifecycleStateMachine.kt`, `VulkanAudioBridgeTest.kt`, `VulkanPresetAndLifecycleTest.kt`, `VulkanLibraryLoaderTest.kt`.
  - Exit code: `0` (zero errors, zero warnings).
- **JUnit 4 run 1** (before exact 90 FPS delta fix in test): `32` tests run, `1` failure (`expected:<1600> but was:<1599>` because `3 * 11_111_111 ns = 33_333_333 ns = 1599.999984` samples).
- **JUnit 4 run 2** (exact `11_111_111 + 11_111_111 + 11_111_112 = 33_333_334 ns` in `VulkanAudioBridgeTest`):
  - Exit code: `0`
  - Result: **`OK (32 tests)`** in `0.268s` (all 17 original Phase 2 tests preserved + 15 new Phase 2B regression tests).
- **Scope audit**: `git diff --name-only 205eb46 -- app/ src/cpp/ src/shaders/ assets/ build.gradle.kts settings.gradle.kts .circleci/` returned exit 0 with empty output.
- **Cleanup**: `rm -rf /tmp/lumen-kt-check` completed; no dependencies permanently installed.

### Remaining validation gaps (not executed in Phase 2B)
- Android-framework-dependent compilation of `VulkanRenderController.kt` and `VulkanVisualizerView.kt` (requires Android SDK / Compose compiler plugin in Gradle).
- Pinned NDK (`27.2.12479018`) CMake build and APK packaging.
- Android device/emulator runtime lifecycle, rotation, audio/silence, preset switching, and Vulkan hardware rendering verification.

## Codex post-2B
Termux clang++ -std=c++17 -Wall -Werror -fPIC -shared -Wl,--no-undefined src/cpp/*.cpp -landroid -llog -lvulkan (temporary output) exited 0. nm -D confirmed four exports.
K2JVMCompiler 2.0.21 -jvm-target 17 with temporary compile-only Android stubs, including controller and excluding Compose view, exited 0. JUnitCore 4.13.2 ran all three suites twice, 32/32 both times. javap -s confirmed native descriptors. No real SDK, Compose, GPU error injection or runtime test. Chunk has no configured validation commands. Manual checks used for this local checkpoint.
