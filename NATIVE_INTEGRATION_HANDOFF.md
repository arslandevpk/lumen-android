# Lumen native handoff
Use src/cpp/CMakeLists.txt to build lumen_vulkan with C++17 and exceptions enabled. Package assets/vulkan/*.spv at vulkan/ inside APK assets. Keep existing engines independent.

## AGY
Retain com.lumen.viz.ui.VulkanNative signatures and library name. Keep JNI names through shrinking. Serialize all four calls on one render thread. Keep AssetManager strongly referenced. After surface creation call create(surface, assets, presetId). Handle zero as failure. Lowercase IDs containing ferrofluid, synthwave or particle select those presets. Default is Nebula Tunnel.
Send resize on size changes, suspend drawing for zero dimensions. Pass monotonic nanoseconds. Stop callbacks, drain queued frames and destroy each nonzero handle once before the surface is released. Clear the handle and recreate on surface replacement or preset switch. Do not race destroy against rendering. Fatal Vulkan errors log and disable rendering until recreation.

## Audio
Supply fresh mono floats in [-1,1] at the actual sample rate. Queue immutable PCM blocks from capture. Deliver each sample once. Empty PCM resets DSP, so supply silence samples for timed silence. Pass empty bands and spectrum arrays for independent DSP. Bands input reserved. Nonempty spectrum overrides FFT display only. Intensity range 0 to 1.
Hann 1024, hop 512, 128 linear groups of four positive bins and 48 log bands. Test via c++ -std=c++17 src/cpp/AudioDspProcessor.cpp src/cpp/tests/dsp.cpp -o /tmp/lumen-test && /tmp/lumen-test.

## Graphics
One frame in flight. Wait for fence before rewriting coherent mapped buffers. Presentation semaphore per swapchain image. Set 0 binding 0 spectrum SSBO, binding 1 time UBO. Fragment push constants are beat, gain, intensity, elapsed seconds. Four-vertex strip with vec2 input except Particle Ocean which generates vertices. Requires combined graphics/present queue and coherent host memory.

## Outstanding verification
Termux Android Clang direct link passed. Run project NDK and Gradle builds separately. Test all four presets with Vulkan validation enabled, audio and silence, rotation, repeated switching, pause/resume and surface loss. Measure frame pacing and memory. No device rendering or APK test performed yet.
