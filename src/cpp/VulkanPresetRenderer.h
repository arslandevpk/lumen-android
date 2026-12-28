#pragma once
#include <android/asset_manager.h>
#include <android/native_window.h>
#include <cstddef>
#include <cstdint>

class VulkanPresetRenderer final {
public:
    bool initialize(ANativeWindow* window, AAssetManager* assets, const char* presetId);
    void resize(uint32_t width, uint32_t height);
    void render(const float* monoPcm, size_t pcmCount, const float* bands, size_t bandCount,
                const float* spectrum, size_t spectrumCount, float intensity,
                int32_t sampleRateHz, int64_t frameTimeNanos);
    void release();
};
