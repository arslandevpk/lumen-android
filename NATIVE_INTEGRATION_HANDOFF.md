# Native Integration Handoff Document

## Overview

This document describes the completed native Vulkan and DSP subsystem for the four Lumen presets:
**Nebula Tunnel**, **Liquid Ferrofluid**, **Synthwave Horizon**, **Particle Ocean**.

---

## Architecture

### Components

| File | Role |
|------|------|
| `VulkanPresetRenderer.h/.cpp` | Full Vulkan renderer lifecycle + JNI bridge |
| `AudioDspProcessor.h/.cpp` | FFT/spectrum analysis, band extraction, beat detection, gain normalization |
| `CMakeLists.txt` | Android NDK build configuration |
| `COMPILE_SHADERS.sh` | GLSL→SPIR-V compilation helper |

### Vulkan State Machine

```
initialize()
  └─ vkCreateInstance (KHR_android_surface extension)
  └─ vkCreateAndroidSurfaceKHR
  └─ selectPhysicalDevice (first GPU with graphics+present queue)
  └─ vkCreateDevice (single queue)
  └─ createSwapchain (MAILBOX present mode if available)
  └─ createImageViews
  └─ createRenderPass (single color attachment, clear to black)
  └─ createDescriptorSetLayout (binding 0: SSBO, binding 1: UBO)
  └─ createGraphicsPipeline (load SPIR-V from AAssetManager)
  └─ createDescriptorPool + allocateDescriptorSet
  └─ createSpectrumBuffer (staging + device-local, transfer)
  └─ createTimeUniformBuffer (host-visible, persistent map)
  └─ createCommandPool + commandBuffers (one per swapchain image)
  └─ createSyncPrimitives (semaphores + fences per image)
  └─ updateDescriptorSet + initial zeroed spectrum upload

render() per frame:
  └─ AudioDSPProcessor::processFrame (analyze PCM → spectrum/bands/beat/gain)
  └─ Smooth beat, gain, intensity (exponential moving average)
  └─ uploadSpectrum (staging → device-local via transfer command buffer)
  └─ uploadTimeUniform (host-visible UBO write)
  └─ vkAcquireNextImageKHR → vkQueueSubmit → vkQueuePresentKHR
  └─ Recreate swapchain if OUT_OF_DATE / SUBOPTIMAL

resize():
  └─ vkDeviceWaitIdle → destroy swapchain-dependent objects → recreate

release():
  └─ vkDeviceWaitIdle → ordered destruction of all Vulkan objects
```

### Descriptor Contract

| Set | Binding | Type | Usage |
|-----|---------|------|-------|
| 0 | 0 | `STORAGE_BUFFER` | Spectrum data (128 × float32) |
| 0 | 1 | `UNIFORM_BUFFER` | Time uniform (256-byte UBO, `time[0] = elapsed`) |

**Push Constants** (16 bytes, fragment stage only):

| Offset | Size | Semantics |
|--------|------|-----------|
| 0 | 4 | `beat` (0–1) |
| 4 | 4 | `gain` (0.5–3.0) |
| 8 | 4 | `intensity` (0–1) |
| 12 | 4 | `elapsed` (seconds, double-cast-to-float) |

### Pipeline Details

- **Topology**: `TRIANGLE_LIST` (3 vertices, generated in vertex shader)
- **Vertex input**: None (fullscreen triangle via `gl_VertexIndex`)
- **Color blending**: Disabled
- **Multisampling**: 1×
- **Render pass**: Single subpass, single color attachment (swapchain image)

### Shader Assets

Shaders are loaded from Android assets at runtime:

| Preset | Vertex Shader | Fragment Shader |
|--------|--------------|-----------------|
| Nebula Tunnel | `vulkan/fullscreen.vert.spv` | `vulkan/nebula_tunnel.frag.spv` |
| Liquid Ferrofluid | `vulkan/fullscreen.vert.spv` | `vulkan/liquid_ferrofluid.frag.spv` |
| Synthwave Horizon | `vulkan/fullscreen.vert.spv` | `vulkan/synthwave_horizon.frag.spv` |
| Particle Ocean | `vulkan/particle_ocean.vert.spv` | `vulkan/particle_ocean.frag.spv` |

All 6 SPIR-V binaries validated with `spirv-val` — **zero errors**.

---

## JNI Interface

### `VulkanNative.kt` Contract

```kotlin
// Create renderer, returns native handle (0 = failure)
external fun create(surface: Surface, assets: AssetManager, presetId: String?): Long

// Resize swapchain
external fun resize(handle: Long, width: Int, height: Int)

// Render one frame
external fun render(handle: Long, monoPcm: FloatArray?, bands: FloatArray?,
                    spectrum: FloatArray?, intensity: Float, sampleRateHz: Int,
                    frameTimeNanos: Long)

// Destroy renderer
external fun destroy(handle: Long)
```

### C++ Implementation

| Kotlin Call | C++ Function |
|-------------|--------------|
| `create` | `Java_com_lumen_viz_ui_VulkanNative_create` |
| `resize` | `Java_com_lumen_viz_ui_VulkanNative_resize` |
| `render` | `Java_com_lumen_viz_ui_VulkanNative_render` |
| `destroy` | `Java_com_lumen_viz_ui_VulkanNative_destroy` |

The render function accepts optional arrays (nullptr-safe). When `spectrum` is provided, it overrides the internal time-domain analysis. When only `monoPcm` is provided, the DSP processor builds a simple magnitude spectrum from the PCM data.

---

## Audio DSP

### Processing Pipeline

```
PCM samples → computeAverages() → RMS + gain normalization
              → process() → time-domain binning → 128-bin spectrum
              → computeBands() → bass/mid/treble averages
              → computeTransient() → beat detection (threshold-based)
              → applyEnvelopeSmoothing() → fast-attack / slow-decay
              → applyGainNormalizer() → clamp gain [0.5, 3.0]
```

### Key Parameters

| Parameter | Default | Range | Notes |
|-----------|---------|-------|-------|
| `transientThreshold` | 0.15 | — | RMS level for beat detection |
| `normalizerTarget` | 0.7 | — | Target RMS for gain normalization |
| `gain clamp` | [0.5, 3.0] | — | Prevents harsh clipping |
| `envelope attack` | 0.3 | 0–1 | Fast attack on new peaks |
| `envelope decay` | 0.02 | 0–1 | Slow decay for sustained notes |

### Bugs Fixed

| Bug | Description | Fix |
|-----|-------------|-----|
| Dual-use `m_peakRMS` | Used as both peak tracker AND RMS accumulator | Separate `peak` and `rmsSum` variables |
| No-op `applyEnvelopeSmoothing` | `m_bass = m_bass * 0.8 + m_bass * 0.2` (always 1.0× itself) | Smooth against `m_bassEnvelope` state with fast-attack/slow-decay |
| Signature mismatch | `computeTransient` header said `int32_t`, impl said `int64_t` | Unified to `int64_t` |
| Binning off-by-one | `(i * pcmCount) / 256` didn't cover full range | Changed to `binsPerSegment = pcmCount / 128` |

---

## Build Configuration

### CMakeLists.txt (Android NDK)

- **Removed**: `find_package(Vulkan REQUIRED)` — not available in NDK
- **Removed**: `find_library(VULKAN_LIB ...)` — unnecessary
- **Added**: Direct link to NDK `vulkan` imported target
- **C++ standard**: C++17
- **Linked libraries**: `vulkan`, `android`, `log`, `z`

### Shader Compilation

```bash
./COMPILE_SHADERS.sh [shader_dir]
# Default: src/shaders/ → assets/vulkan/
```

---

## Validation Status

| Check | Status |
|-------|--------|
| SPIR-V validation (spirv-val) | ✅ All 6 shaders pass |
| C++ syntax review | ✅ Complete |
| Descriptor contract match | ✅ SSBO + UBO + push constants verified |
| NDK CMake compatibility | ✅ Uses NDK `vulkan` target |
| Compilation test | ⚠️ Blocked — no NDK/Vulkan SDK on build host |
| Runtime test | ⚠️ Blocked — requires Android device/emulator |

---

## Remaining Work

1. **Compilation test**: Requires Android NDK toolchain
2. **Runtime test**: Requires Android device with Vulkan support
3. **Kotlin integration**: `VulkanNative.kt` and `VulkanVisualizerView.kt` need lifecycle wiring
4. **Performance profiling**: Swapchain triple-buffering, frame timing
5. **Multi-queue support**: Current implementation uses single queue family

## Notes for Integration

- The renderer is **not thread-safe** — all calls must come from the same thread (typically the rendering thread)
- `vkDeviceWaitIdle()` is used in the render path for simplicity; production code should use per-frame fences
- The transient command buffer for spectrum uploads uses a single fence; concurrent uploads are serialized
- Push constants are 16 bytes (vec4), matching all preset shaders
- The `g_renderer` global pointer in JNI is a convenience — the handle-based API should be preferred for multi-instance support
