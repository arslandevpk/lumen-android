# Lumen Vulkan - Quick Start Guide

Get up and running with the Lumen Vulkan Audio Visualizer in under 5 minutes.

## 🚀 What You Already Have ✨

✅ Complete C++17 Android Vulkan renderer with JNI bridge
✅ 4 artistic GPU shaders (nebula, ferrofluid, synthwave, particles)
✅ AudioDSP processor with spectrum analysis
✅ Kotlin Compose integration layer
✅ Build configuration (CMake + Gradle)
✅ Documentation and verification tools

## 📋 What You Need

Minimum requirements:
- **Android API 24+** (Android 7.0+, Vulkan requires OpenGL ES 3.1+)
- **Android NDK r23c+** (for C++17 support)
- **CMake** (3.22.1+ for building native code)

## 🎯 Installation Steps

### Step 1: Choose Your Integration Style

#### Option A: Clone & Extend (Recommended for new projects)

```bash
# Copy the whole `src` folder to your app
cp -r /root/lumen-presets/src /path/to/your/app/src/

# Move build configs where needed
cp /root/lumen-presets/src/cpp/CMakeLists.txt /path/to/your/app/src/main/cpp/
```

#### Option B: Copy Individual Components

```bash
# Copy the core modules
cp /root/lumen-presets/src/cpp/VulkanPresetRenderer.{h,cpp} your/path/
cp /root/lumen-presets/src/cpp/AudioDspProcessor.{h,cpp} your/path/
cp /root/lumen-presets/src/kotlin/com/lumen/viz/ui/VulkanNative.kt your/path/
cp /root/lumen-presets/src/kotlin/com/lumen/viz/ui/VulkanVisualizerView.kt your/path/
```

### Step 2: Configure Your Build

#### Your app's build.gradle.kts

```kotlin
android {
    compileSdk = 34
    defaultConfig {
        // Add external native build
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                cppFlags += "-fvisibility=hidden"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            // IMPORTANT: Add shader assets here
            assets.srcDirs("src/main/assets", "src/main/assets/vulkan")
        }
    }
}
```

#### CMakeLists.txt (src/main/cpp/CMakeLists.txt)

```cmake
cmake_minimum_required(VERSION 3.22.1)
project(lumen_vulkan)

set(CMAKE_CXX_STANDARD 17)

add_library(lumen_vulkan
    SHARED
    VulkanPresetRenderer.cpp
    AudioDspProcessor.cpp
)

find_package(Vulkan REQUIRED)

target_link_libraries(lumen_vulkan
    ${VULKAN_LIB}
    android
    log
)
```

### Step 3: Compile Shaders

```bash
# Run the provided script
chmod +x COMPILE_SHADERS.sh
./COMPILE_SHADERS.sh src/shaders

# Verify output
ls -lh assets/vulkan/*.spv
```

**Expected output:**
```
-rw-r--r-- 1 user group 4.3K assets/vulkan/fullscreen.vert.spv
-rw-r--r-- 1 user group 2.1K assets/vulkan/nebula_tunnel.frag.spv
-rw-r--r-- 1 user group 2.3K assets/vulkan/liquid_ferrofluid.frag.spv
...
```

### Step 4: Integrate into Your Compose UI

```kotlin
@Composable
fun AudioVisualizerScreen() {
    // Your existing Compose content
    Column {
        Text("Welcome! Loading visualizer...")
    }

    // Add Vulkan visualizer
    VulkanVisualizerView(modifier = Modifier.fillMaxSize())
}
```

### Step 5: Supply Audio Data

```kotlin
// In your audio processing loop (e.g., AudioTrack callback)
val monoPcm = FloatArray(bufferSize)
// ... fill monoPcm with PCM data ...

val bands = FloatArray(48)  // Get from AudioDSPProcessor
val spectrum = FloatArray(128)  // Get from AudioDSPProcessor
val intensity = calculateIntensity(bands)

VulkanNative.render(
    handle = gpuHandle,
    monoPcm = monoPcm,
    bands = bands,
    spectrum = spectrum,
    intensity = intensity,
    sampleRate = audioSampleRate,
    frameTime = System.nanoTime()
)
```

## 🧪 Verification

### Test on Android Device

```bash
# Connect device
adb devices

# Run your app
adb install -r path/to/app-debug.apk

# Test Vulkan
adb logcat | grep -i vulkan
```

### Run Unit Tests

```bash
./gradlew test
```

## 🎨 Customization

### Change Audio Preset

```kotlin
// Pass preset ID to initialization
val gpuHandle = VulkanNative.create(
    surface,
    assets,
    "vk_nebula_tunnel"  // Change to: vk_liquid_ferrofluid, etc.
)
```

### Adjust Visual Sensitivity

```cpp
// In AudioDSPProcessor.cpp, adjust these params:
m_transientThreshold = 0.15f;  // Higher = less sensitive
m_beatPulse boost = 1.5f;     // Increase for more dramatic effect
```

## ❓ Troubleshooting

### Shader Compilation Fails

**Problem**: glslangValidator errors

**Solution**:
```bash
# Install newer glslangValidator (13.0+ recommended)
# Or compile manually:
glslangValidator -V src/shaders/nebula_tunnel.frag.glsl \
    -o assets/vulkan/nebula_tunnel.frag.spv
```

### "No signal" in Visualizer

**Problem**: Surface not valid

**Solution**:
```kotlin
// Ensure surface is valid before Vulkan create
surface?.also { s ->
    VulkanNative.create(s, assets, "vk_nebula_tunnel")
}
```

### Build Fails: C++17 not recognized

**Problem**: NDK version too old

**Solution**: Upgrade to NDK r23c+ (for C++17 support)

## 📖 Next Steps

1. **Read INTEGRATION.md** for advanced configuration
2. **Review VERIFICATION.md** for testing best practices
3. **Explore PROJECT_SUMMARY.md** for full feature list
4. **Customize shaders** for your artistic vision

## 🎓 Want to Learn More?

- **Vulkan Programming**: https://www.khronos.org/registry/vulkan/specs/1.3/html/index.html
- **JavaFX Native**: https://docs.oracle.com/javase/8/javafx/tech-notes/guides/native_interface/
- **Android Vulkan**: https://developer.android.com/ndk/reference/group/vulkan

## 🏆 You're Ready!

The module is fully functional. Start your creative journey with your audio visualizer today!

**Questions?** See the documentation files for details.
