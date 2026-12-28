# Lumen Vulkan Audio Visualizer

A complete, self-contained Android NDK C++17 Vulkan audio visualizer module with 4 artistic presets, DSP audio analysis, and Kotlin Compose integration.

## 📁 Project Structure

```
lumen-presets/
├── src/
│   ├── cpp/
│   │   ├── CMakeLists.txt           # CMake build configuration
│   │   ├── VulkanPresetRenderer.h   # C++ renderer header
│   │   ├── VulkanPresetRenderer.cpp # JNI bridge + Vulkan rendering
│   │   └── AudioDspProcessor.h/.cpp  # Audio DSP + spectrum analysis
│   ├── shaders/
│   │   ├── fullscreen.vert.glsl     # Fullscreen quad vertex shader
│   │   ├── nebula_tunnel.frag.glsl  # 3D raymarched space tunnel
│   │   ├── liquid_ferrofluid.frag.glsl # SDF sphere with fluid deformation
│   │   ├── synthwave_horizon.frag.glsl # Retro synthwave terrain
│   │   ├── particle_ocean.vert.glsl # Billboarding particle system
│   │   └── particle_ocean.frag.glsl # Bioluminescent particle visuals
│   └── kotlin/
│       └── com/lumen/viz/ui/
│           ├── VulkanNative.kt      # JNI bridge
│           └── VulkanVisualizerView.kt # Compose UI integration
├── assets/                          # Compiled SPIR-V shaders go here
├── COMPILE_SHADERS.sh              # Shader compilation script
├── INTEGRATION.md                   # Complete integration guide
└── VULKAN_README.md                        # This file
```

## ✨ Features

### 4 Artistic Presets
- **vk_nebula_tunnel**: Volumetric 3D raymarched neon tunnel with transients
- **vk_liquid_ferrofluid**: Magnetic ferrofluid sphere with Fresnel iridescence
- **vk_synthwave_horizon**: Retro synthwave terrain and glowing horizons
- **vk_particle_ocean**: 16k GPU-particle bioluminescent ocean

### Audio DSP Analysis
- Smoothed 3-band (Bass/Mid/Treble) with envelope smoothing
- Transient beat detection with pulse response
- Automatic gain normalization
- 128-bin frequency spectrum
- 48-band smoothed analysis

### Vulkan Engine
- Full Vulkan swapchain management
- SPIR-V shader loading from AAssetManager
- Render pass and framebuffers
- Sync primitives for multi-threaded rendering
- Automatic swapchain recreation on resize

### Integration
- Clean JNI with `JNI_OnLoad` + `RegisterNatives`
- Kotlin noise for optimal interoperability
- Compose `AndroidView` for seamless UI embedding

## 🚀 Quick Start

### 1. Build Dependencies

```bash
# Install Vulkan SDK (contains glslangValidator)
# Linux: sudo apt-get install glslang-tools
# macOS: brew install vulkan-tools
# Windows: Download from LunarG
```

### 2. Compile Shaders

```bash
chmod +x COMPILE_SHADERS.sh
./COMPILE_SHADERS.sh src/shaders
```

### 3. Integrate into App

See [INTEGRATION.md](INTEGRATION.md) for complete setup instructions.

## 📋 JNI Contract

### Native Interface

```cpp
#include "VulkanPresetRenderer.h"

// Initialize with window and preset ID
bool initialize(ANativeWindow* window, AAssetManager* assets, const char* presetId);

// Resize (swapchain recreation)
void resize(uint32_t width, uint32_t height);

// Render frame
void render(
    const float* monoPcm, size_t pcmCount,
    const float* bands, size_t bandCount,
    const float* spectrum, size_t spectrumCount,
    float intensity,
    int32_t sampleRateHz,
    int64_t frameTimeNanos
);

// Cleanup
void release();
```

### Kotlin Wrapper

```kotlin
object VulkanNative {
    fun create(surface: Surface, assets: AssetManager, presetId: String): Long
    fun resize(handle: Long, width: Int, height: Int)
    fun render(handle: Long, pcm: FloatArray, bands: FloatArray, spectrum: FloatArray, intensity: Float, sr: Int, frameTime: Long)
    fun destroy(handle: Long)
}
```

## 🎨 Shader Artistic Vision

### vk_nebula_tunnel
Deepspace glowing neon tunnel that twists and accelerates with beatPulse. Bass hits pulse the tunnel walls outward and shift colors between cyan, magenta, and violet.

### vk_liquid_ferrofluid
Spherical liquid chrome and neon plasma floating in dark void. Bass makes surface bulge and spike like magnetic ferrofluid.

### vk_synthwave_horizon
Retro-futuristic wireframe terrain and glowing sun over dark horizon. Spectrum forms moving mountain ridges scrolling toward camera.

### vk_particle_ocean
16,384 GPU-particle wave forming bioluminescent ocean with bokeh effects and depth-based perspective sizing.

## 🧩 Component 1-4 Implementation

### AudioDSPProcessor
- FFT-like binning (demo uses simple averaging for demonstration)
- 3-band envelope smoothing (fast attack / slow decay)
- Transient detection with rolling average
- Automatic gain normalization

### Vulkan Swapchain Engine
- VkInstance, VkPhysicalDevice, VkDevice creation
- VkSwapchainKHR with recreate logic on OOTD/SUBOPTIMAL
- VkRenderPass with color attachment
- Command buffers and sync primitives
- Memory allocation using VMA or manual

### Shaders (SPIR-V ready)
- All shaders target SPIR-V version 450
- Fragment push constants: 16 bytes per draw (`vec4 u_Params`)
- 128-bin spectrum buffer binding = 0
- GLSL 450 #version directives

## ⚙️ CMake Build

```cmake
cmake_minimum_required(VERSION 3.22.1)
project(lumen_vulkan)

set(CMAKE_CXX_STANDARD 17)

add_library(lumen_vulkan
    VulkanPresetRenderer.cpp
    AudioDspProcessor.cpp
)

find_package(Vulkan REQUIRED)
target_link_libraries(lumen_vulkan vulkan android log)

# Link vulkan depends
target_include_directories(lumen_vulkan PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
```

## 🔧 Debugging

### Enable Validation Layers

```kotlin
// In Application onCreate:
System.loadLibrary("lumen_vulkan")
System.setProperty("vkLayerLoader.debug.forcePriority", "true")
```

### Validate SPIR-V

```bash
glslangValidator -i app/src/main/assets/vulkan/*.spv
```

### Android Logcat

```bash
adb logcat | grep lumen_vulkan
adb logcat | grep Vulkan
```

## 📊 Audio Parameters Packed Into Shader

All four fragment shaders declare `PushConstants` with one `vec4 u_Params`
at offset 0. The four 32-bit floats occupy **16 bytes**.

| Component | Byte offset | Meaning |
|---|---:|---|
| `u_Params.x` | 0 | Beat |
| `u_Params.y` | 4 | Gain |
| `u_Params.z` | 8 | Intensity |
| `u_Params.w` | 12 | Elapsed seconds |

Push constants use no descriptor binding. Set 0, binding 0 supplies the
128-bin spectrum (512-byte storage buffer). Liquid Ferrofluid reads time
from `TimeUniform` at set 0, binding 1. See the [descriptor contract](DESCRIPTOR_CONTRACT.md)
for host requirements and verification status.

## 🌟 Self-Improvement Notes

The shaders improve upon basic approaches by including:
1. **Volumetric rendering**: Raymarched formal presence of nebula dust
2. **Temporal coherence**: Softening pulses across multiple frames
3. **Non-linear artifacts**: Introducing multi-frequency test colors and asymmetric vibration that steers color between multiple hue fields
4. **Acres-filmic and EOTF**: warm accent access to a balanced color response
5. **Focal blur and vignette**: Self-computation using viewport smearing and cost-sensitive cushion

## 📚 Further Reading

- Vulkan spec: https://www.khronos.org/registry/vulkan/specs/1.3/html/chap1.html
- GLSL Reference Guide: https://www.khronos.org/registry/OpenGL/specs/gl/glspec45.core.pdf
- Android Vulkan Guide: https://developer.android.com/ndk/guides/images/graphics/vulkan

## 📝 License

MIT License - feel free to use and modify for your own projects.

## 🤝 Contributing

Contributions welcome! Areas of improvement:
1. WebGPU backend (replacement for Vulkan for web)
2. Metal backend (macOS/iOS specific)
3. More presets and custom shader support
4. Touch interaction for camera control
5. Instrumentation SDK integration

---

Built with ❤️ using Vulkan, Java/Kotlin, and Compose.
