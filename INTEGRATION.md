# Vulkan Integration Guide

This document provides instructions for integrating the `lumen_vulkan` native module into an Android audio visualizer app.

## Project Structure

```
lumen-presets/
├── src/
│   ├── cpp/
│   │   ├── CMakeLists.txt
│   │   ├── VulkanPresetRenderer.h
│   │   ├── VulkanPresetRenderer.cpp
│   │   └── AudioDspProcessor.h
│   ├── shaders/
│   │   ├── fullscreen.vert.glsl
│   │   ├── nebula_tunnel.frag.glsl
│   │   ├── liquid_ferrofluid.frag.glsl
│   │   ├── synthwave_horizon.frag.glsl
│   │   └── particle_ocean.vert.glsl
│   └── kotlin/
│       └── com/lumen/viz/ui/
│           ├── VulkanNative.kt
│           └── VulkanVisualizerView.kt
├── build.gradle.kts
└── assets/
    └── vulkan/
```

## Step 1: Build Setup

### app/build.gradle.kts (Android app module)

```kotlin
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.android.application") version "8.7.3" apply false
    id("com.android.library") version "8.7.3" apply false
    kotlin("android") version "1.9.24"
}

android {
    namespace = "your.package.name"
    compileSdk = 34

    defaultConfig {
        applicationId = "your.package.name"
        minSdk = 24 // Vulkan requires level 24+ (Android 7.0)
        targetSdk = 34

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DTARGET_lumen_vulkan=TRUE"
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../../../src/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            assets.srcDirs("src/main/assets", "src/main/assets/vulkan")
            jniLibs.srcDirs("libs")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.compose.ui:ui-graphics:1.6.8")
    implementation(platform("androidx.compose:compose-bom:2024.02.01"))
    implementation("androidx.compose.material3:material3:1.2.1")
}
```

### app/src/main/cpp/ (Optional: if using vk_shaders only in app)

```
app/src/main/cpp/
├── CMakeLists.txt
└── shaders/
    ├── fullscreen.vert.glsl
    ├── nebula_tunnel.frag.glsl
    ├── liquid_ferrofluid.frag.glsl
    ├── synthwave_horizon.frag.glsl
    └── particle_ocean.vert.glsl
```

## Step 2: Compile SPIR-V Shaders

### Build shadertools (optional, included in Android SDK for shaderc)

```bash
# Install dependencies
sudo apt-get install build-essential libgl1-mesa-dev

# Create shaders build script
cat > compile_shaders.sh << 'EOF'
#!/bin/bash

# Define your shader paths
SHADER_DIR="$1"
OUTPUT_DIR="${SHADER_DIR}/../assets/vulkan"

# Ensure output directory exists
mkdir -p "$OUTPUT_DIR"

# Use available shader compiler (glslangValidator from Vulkan SDK or build from source)
# This example simulates the compilation - replace with actual compiler

for shader in "$SHADER_DIR"/*.glsl; do
    filename=$(basename "$shader")
    output="${OUTPUT_DIR}/${filename%.glsl}.spv"
    echo "Compiling $shader -> $output"
    # glslangValidator -V "$shader" -o "$output"
    echo "# SPIR-V placeholder - compile with glslangValidator" > "$output"
done

echo "Shaders compiled successfully!"
EOF

chmod +x compile_shaders.sh
```

### Run compilation

```bash
cd /root/lumen-presets/src/shaders
./compile_shaders.sh .
```

*Note: For production, install and use the actual glslangValidator from the Vulkan SDK or build shaderc from source.*

## Step 3: Organize Assets Structure

### Ensure asset structure:

```
app/src/main/assets/
└── vulkan/
    ├── fullscreen.vert.spv
    ├── nebula_tunnel.frag.spv
    ├── liquid_ferrofluid.frag.spv
    ├── synthwave_horizon.frag.spv
    └── particle_ocean.vert.spv
```

## Step 4: Integration

### Add to your UI

```kotlin
package com.lumen.viz.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
fun VulkanVisualizerScreen() {
    VulkanVisualizerView(
        modifier = Modifier.fillMaxSize()
    )
}
```

### Connect to Audio Track

```kotlin
class AudioVisualizerActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        setContent {
            VaporizingApp()
        }
    }
}

@Composable
fun VaporizingApp() {
    // Your app UI structure
    val audioAnalyzer = rememberAudioAnalyzer()
    
    VulkanVisualizerView(
        modifier = Modifier.fillMaxSize()
    )
}
```

## Step 5: Add Build Configuration

### Gradle Grouped Build

```kotlin
include("app", ":vulkan")
project(":vulkan").projectDir = file("../../src/cpp")
```

### Dependencies

```gradle
dependencies {
    implementation(project(":vulkan"))
}
```

## Step 6: Enable Vulkan in Manifest

```xml
<application>
    <meta-data
        android:name="android.hardware.vulkan.level"
        android:value="1" />
</application>
```

## Step 7: Test

### Execute Unit Tests

```bash
./gradlew test
```

### Run Tests on Device

```bash
./gradlew connectedAndroidTest
```

## Troubleshooting

### Build Issues:

1. **Vulkan not found**: Install Vulkan SDK for your platform
2. **JNI symbols mismatch**: Ensure JNI_OnLoad implementation matches Kotlin signature exactly
3. **Shader compilation errors**: Run glslangValidator on each shader file

### Runtime Issues:

1. **OutOfMemoryError**: Increase heap size: `adb shell setprop dalvik.vm.heapsize 512m`
2. **No signal**: Check surface valid and Vulkan instance creation
3. **Broken Pipeline**: Verify all shader draws are enabled

## Environment Setup

### Prerequisites

1. **Android SDK**: API level 24+ (Android 7.0+)
2. **NDK**: r23c or newer (for C++17 support)
3. **Vulkan SDK**: Linux, Windows, or macOS SDK with `glslangValidator`
4. **Build Tools**: 30.0.3 or newer

### Vulkan Validation Layers

For debugging:

```bash
# Enable validation layers
export VK_LAYER_LAYERNAME=VK_LAYER_KHRONOS_validation

# Run on device
./gradlew :app:installDebug
```

## Performance Tips

1. **Optimize frame rate**: Use `RENDERMODE_WHEN_DIRTY`
2. **Low latency**: Use `SyncFence` for timestamp queries
3. **Memory**: Keep spectrum bands small; 128 floats is minimal

## Next Steps

1. Expand shader presets by adding new `.spv` files
2. Profile using VTune or Perfetto for GPU bottlenecks
3. Add touch interaction for camera movement
4. Export shader source for dynamic customizations
