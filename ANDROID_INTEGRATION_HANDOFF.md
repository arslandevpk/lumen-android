# Android Integration Handoff — Lumen Phase 2 (Vulkan Subsystem)

Target branch: `lumen-presets`
Native baseline: `205eb46`
Checkpoint 0 baseline: `5e5aca4`
Phase 2 Kotlin implementation commits: `d7f47ce`, `6c82776`, `10f6556`, `bf8a353`, `1405a68` (plus this handoff commit).

> **Scope note:** No files under `app/src/`, `src/cpp/`, `src/shaders/`, `assets/`, Gradle scripts, or `.circleci/` were modified. Existing Lumen visualization engines and MilkDrop remain untouched.

## 1. Implemented Kotlin Components

All production files live under `src/kotlin/com/lumen/viz/ui/` (package `com.lumen.viz.ui`):

| File | Responsibility |
| --- | --- |
| `VulkanNative.kt` | Safe lazy `System.loadLibrary("lumen_vulkan")` wrapper preserving the exact four JNI `external fun` signatures and ABI. |
| `VulkanPreset.kt` | Type-safe `VulkanPreset` enum (all 4 presets), `VulkanErrorCode` enum, and `VulkanRenderState` sealed class. |
| `VulkanAudioBridge.kt` | Standalone `VulkanAudioSink` interface, `VulkanAudioFrame` snapshot, and thread-safe bounded drop-oldest PCM ring buffer with explicit underflow silence fallback and one-shot DSP reset. Zero Android deps. |
| `VulkanLifecycleStateMachine.kt` | Pure-Kotlin lifecycle, generation counter, duplicate-callback prevention, and preset-switch state machine. Zero Android deps. |
| `VulkanRenderController.kt` | Dedicated `HandlerThread("LumenVulkanRender", Process.THREAD_PRIORITY_DISPLAY)`, render-thread `Choreographer` frame pacing, serialized native calls, strong `AssetManager` retention, and synchronous bounded teardown latch. |
| `VulkanVisualizerView.kt` | Repaired `SurfaceView` (`SurfaceHolder.Callback`) + Jetpack Compose `AndroidView` composable with `LocalLifecycleOwner` pause/resume and disposal cleanup. |

Standalone JUnit 4 unit tests under `src/test/kotlin/com/lumen/viz/ui/`:
- `VulkanAudioBridgeTest.kt`
- `VulkanPresetAndLifecycleTest.kt`

## 2. Preset Identifiers (Native Match Verified)

Matches `strstr()` checks in `src/cpp/VulkanPresetRenderer.cpp` (lines 714–718):

| Enum | `nativeId` | `displayName` | Native index |
| --- | --- | --- | --- |
| `VulkanPreset.NEBULA_TUNNEL` | `"vk_nebula_tunnel"` | Nebula Tunnel | `0` (default) |
| `VulkanPreset.LIQUID_FERROFLUID` | `"vk_liquid_ferrofluid"` | Liquid Ferrofluid | `1` (`"ferrofluid"`) |
| `VulkanPreset.SYNTHWAVE_HORIZON` | `"vk_synthwave_horizon"` | Synthwave Horizon | `2` (`"synthwave"`) |
| `VulkanPreset.PARTICLE_OCEAN` | `"vk_particle_ocean"` | Particle Ocean | `3` (`"particle"`) |

`VulkanPreset.fromId(id, strict = false)` supports exact IDs, enum names, and case-insensitive substring matching. Native C++ `strstr` is case-sensitive, so always pass `preset.nativeId` (lowercase).

## 3. Public API & Usage Examples

### Jetpack Compose Integration
```kotlin
val audioBridge = remember { VulkanAudioBridge() }

VulkanVisualizerView(
    modifier = Modifier.fillMaxSize(),
    preset = VulkanPreset.LIQUID_FERROFLUID,
    audioBridge = audioBridge,
    onRenderStateChanged = { state ->
        // Invoked on LumenVulkanRender thread; post to main/snapshot state if needed.
        if (state is VulkanRenderState.Failed) {
            Log.e("Lumen", "Vulkan error ${state.code}: ${state.message}", state.cause)
        }
    },
)
```

### PCM Audio Producer Contract
```kotlin
// Call from audio capture thread:
audioBridge.setIntensity(0.85f) // clamped to [0f, 1f], NaN -> 0f
audioBridge.submitPcm(monoSamples, sampleRateHz = 48_000)

// Intentional DSP reset (optional, sends one empty PCM array):
audioBridge.requestReset()
```
- Supply **fresh** mono float samples normalized to `[-1, 1]`. Each sample is delivered once.
- Valid `sampleRateHz`: `8_000..384_000` (out-of-range submissions are ignored). Changing sample rate clears queued samples from the previous rate so mixed rates are never fed together.
- Non-finite values (`NaN`, `±Infinity`) are replaced with `0f`; out-of-range values are clamped to `[-1f, 1f]`.
- Overflow policy: **drop-oldest** (default ring capacity `16_384` samples ≈ 341 ms at 48 kHz; max drain per frame `2_048`).
- Underflow policy: returns a reusable zero-filled `512`-sample silence array so native DSP decays smoothly instead of resetting on empty input.
- External `bands` and `spectrum` arrays are passed as `EMPTY_BANDS` / `EMPTY_SPECTRUM` to preserve independent native 1024-point Hann FFT processing.
- Do **not** retain `VulkanAudioFrame.pcm` across frames (reused by render thread).

## 4. JNI & Native Library Contract

- Package: `com.lumen.viz.ui`
- Object: `VulkanNative`
- Library: `lumen_vulkan` (`liblumen_vulkan.so`)
- Exports verified 1:1 against `src/cpp/VulkanPresetRenderer.cpp`:
  - `create(surface: Surface, assets: AssetManager, presetId: String): Long`
  - `resize(handle: Long, width: Int, height: Int)`
  - `render(handle: Long, monoPcm: FloatArray, bands: FloatArray, spectrum: FloatArray, intensity: Float, sampleRateHz: Int, frameTimeNanos: Long)`
  - `destroy(handle: Long)`
- `VulkanNative.ensureLoaded()` catches `UnsatisfiedLinkError` and `SecurityException` without crashing; `create() == 0L` transitions to `VulkanRenderState.Failed(VULKAN_INIT_FAILED)`.
- Required R8/ProGuard keep rule:
```proguard
-keep class com.lumen.viz.ui.VulkanNative {
    native <methods>;
}
```

## 5. Threading, Surface & Disposal Guarantees

- **Single thread ownership:** All four JNI calls execute exclusively on `LumenVulkanRender`.
- **Frame pacing:** `Choreographer.getInstance()` is acquired on the render thread. A single `frameCallbackScheduled` flag prevents duplicate callbacks; `surfaceGeneration` rejects stale callbacks.
- **AssetManager lifetime:** `context.applicationContext.assets` is strongly referenced in `retainedAssets` for the entire lifetime of any nonzero native handle (no Activity Context leak).
- **Synchronous teardown:** `onSurfaceDestroyed()` and `release()` wait up to `2_000 ms` on a `CountDownLatch` so `VulkanNative.destroy()` completes before Android releases the `Surface`.
- **Zero dimensions:** Suspends frame scheduling without destroying the handle; resumes when positive dimensions arrive.
- **Preset switch:** Unchanged preset is a no-op. Changing preset destroys the old handle and creates the new one on the same valid surface. Failed init enters `Failed` without silently falling back to another engine.

## 6. Dependencies & Packaging Requirements (for Copilot)

Existing `app/build.gradle.kts` already satisfies the Kotlin/Compose dependencies (`compileSdk = 35`, `minSdk = 31`, `compose-bom:2024.10.01`, `lifecycle-viewmodel-compose:2.8.7`, `junit:junit:4.13.2`).

Remaining integration steps for Copilot (in recommended order):
1. Wire `src/cpp/CMakeLists.txt` target `lumen_vulkan` into `app/build.gradle.kts` (`targets += listOf("lumen_milkdrop", "lumen_mic", "lumen_vulkan")`).
2. Package `assets/vulkan/*.spv` into APK assets at `vulkan/*.spv` (matching `AAssetManager_open("vulkan/...")`).
3. Include `src/kotlin/com/lumen/viz/ui/*.kt` in the app Kotlin source set (and `src/test/kotlin/com/lumen/viz/ui/*.kt` in unit tests).
4. Add the R8/ProGuard keep rule from Section 4 to the app proguard rules.
5. Run `./gradlew testDebugUnitTest assembleDebug` (using pinned NDK `27.2.12479018`).
6. Connect Lumen's raw mono audio capture stream to `VulkanAudioBridge.submitPcm(...)` and register the four presets in the app preset menu.
7. Run device/emulator Vulkan validation testing across all four presets (audio, silence, rotation, rapid switching, pause/resume, screen off, surface loss, Compose disposal).

## 7. Known Native Caveats (for Codex Audit)

- In `VulkanPresetRenderer::render()` (`src/cpp/VulkanPresetRenderer.cpp:832-835`), a caught Vulkan exception logs `LOGE` and calls `cleanup()`, setting `initialized_ = false` without returning a failure status to Kotlin. If desired, Codex may consider returning a `jboolean`/`jint` status in a future ABI revision (not modified here to preserve frozen ABI).
- Native `bands` JNI parameter is currently ignored (`nullptr, 0` passed to `r->render`).
- Native `AAssetManager*` is stored raw without a JNI global ref; Kotlin compensates by retaining `applicationContext.assets` strongly for the handle lifetime.

## 8. Validation Status

**Passed in this environment:**
- Static Python audit of all 8 Kotlin files: valid package headers, balanced delimiters, zero forbidden legacy tokens (`GLSurfaceView`, `SurfaceTexture`, `android.content.Assets`, `GLES10`, `delay(`), exact 4/4 JNI symbol match, exact 4/4 preset ID match.
- Scope audit: `git diff --name-only 205eb46 -- app/ src/cpp/ src/shaders/ assets/ build.gradle.kts settings.gradle.kts .circleci/` returned empty.
- `git diff --cached --check` passed on every checkpoint commit.

**Not run in this environment (blocked by missing tools):**
- `kotlinc` / Gradle compilation (not installed; `ANDROID_HOME` and `ANDROID_SDK_ROOT` unset).
- JUnit 4 execution of `VulkanAudioBridgeTest` and `VulkanPresetAndLifecycleTest`.
- Pinned NDK build, APK packaging, Android runtime lifecycle tests, and GPU Vulkan rendering verification.

## 9. Phase 2B Corrective Engineering Updates

Commits on `lumen-presets` after `2e03d97`: `d1f9cda`, `67bc386`, `93959bc`, `b94fe90` (+ final doc commit).

| Defect | Correction | File(s) |
| --- | --- | --- |
| Surface teardown timeout could return silently while native work remained active | Added caller-thread atomic `teardownEpoch` barrier, `VulkanTeardownResult` (`COMPLETED`/`NO_THREAD`/`POST_REJECTED`/`INTERRUPTED`/`TIMED_OUT`), permanent `teardownTimedOut` latch on timeout, non-blocking lock discipline, and explicit `Failed` emission | `VulkanRenderController.kt` |
| Compose `lifecycleOwner` replacement could reuse a released controller | Keyed `remember(appContext, audioBridge, lifecycleOwner)` so changing `lifecycleOwner` or `audioBridge` creates a fresh controller | `VulkanVisualizerView.kt` |
| Window visibility could override activity pause (and vice versa) | Tracked `isActivityResumed` and `isWindowVisible` independently; effective rendering and audio activity require both plus surface/size/handle | `VulkanLifecycleStateMachine.kt`, `VulkanRenderController.kt`, `VulkanVisualizerView.kt` |
| Native library loading race (`loadAttempted` set before load completed) | Extracted atomic `VulkanLibraryLoader` with single immutable `@Volatile` `LoadState` (`Unloaded` -> `Loaded` / `Failed(error)`) | `VulkanNative.kt` |
| Fixed 512-sample silence underflow regardless of refresh rate / frame delta | Added monotonic frame-timestamp pacing with fractional remainder carry, 100 ms gap clamp, duplicate/backwards guard, 1-frame jitter grace, sustained partial underflow zero-padding, and timing reset on pause/resume/rate change | `VulkanAudioBridge.kt`, `VulkanRenderController.kt` |
| Redundant native `resize()` after preset switch | Tracked `appliedNativeWidth`/`appliedNativeHeight` per native handle with single authoritative `applyResizeIfNeededOnThread()` path | `VulkanLifecycleStateMachine.kt`, `VulkanRenderController.kt` |
| Rapid resize/preset queue buildup & listener thread/exception safety | Coalesced pending resize and preset requests to latest value; dispatched `onStateChanged` asynchronously on main looper with exception isolation | `VulkanRenderController.kt` |

### Native Limitation Reserved for Codex
- `VulkanPresetRenderer::render()` calls `vkWaitForFences(..., UINT64_MAX)` (`src/cpp/VulkanPresetRenderer.cpp:792`) and swallows caught Vulkan exceptions via `cleanup()` without returning a status to Kotlin. Absolute preemption of an already-entered blocking Vulkan call and deterministic failure propagation require native changes by Codex (ABI left untouched in Phase 2B).
- Recommended Kotlin integration point once Codex adds native failure reporting: inside `VulkanRenderController.onDoFrame()`, check the returned status/error code immediately after `VulkanNative.render()` and route failures through `handleNativeErrorOnThread(...)`.

### Phase 2B Verified Test Results
- Compiled `VulkanNative.kt`, `VulkanPreset.kt`, `VulkanAudioBridge.kt`, `VulkanLifecycleStateMachine.kt`, and all 3 JUnit 4 test suites (`VulkanAudioBridgeTest`, `VulkanPresetAndLifecycleTest`, `VulkanLibraryLoaderTest`) with temporary Kotlin 2.0.21 (`-jvm-target 17`, zero errors, zero warnings; `Surface`/`AssetManager` compile-only stubs).
- Executed `org.junit.runner.JUnitCore`: **`OK (32 tests)`** in `0.268s` (all 17 Phase 2 tests preserved + 15 new Phase 2B regression tests).
- Temporary `/tmp/lumen-kt-check` removed. Android-framework-dependent compilation (`VulkanRenderController.kt`, `VulkanVisualizerView.kt`), NDK build, APK packaging, and GPU device rendering remain pending in Gradle/device environments.

## Codex follow-up after 0141039 — supersedes native error caveat
JNI render remains void. Fatal C++ frame exceptions become IllegalStateException after PCM release. The controller catches this, cancels frames, destroys the handle and emits Failed. A fence wait skips the frame after 50 ms and raises a fatal error after 10 consecutive timeouts. Driver calls including vkDeviceWaitIdle may still block. A teardown timeout cannot guarantee surface safety. Verify on device with surface loss, rapid switches and backgrounding. Resume and selection state survive epoch changes while stale native work is rejected. Run pinned Gradle/NDK compile before APK acceptance.
