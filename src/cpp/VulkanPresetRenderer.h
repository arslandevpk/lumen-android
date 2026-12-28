#pragma once

#include <android/asset_manager.h>
#include <android/native_window.h>
#include <cstddef>
#include <cstdint>

// Forward declarations for Vulkan — the NDK provides vulkan.h via the build.
struct VkInstance;
struct VkPhysicalDevice;
struct VkDevice;
struct VkSurfaceKHR;
struct VkSwapchainKHR;
struct VkRenderPass;
struct VkPipeline;
struct VkPipelineLayout;
struct VkDescriptorSetLayout;
struct VkDescriptorPool;
struct VkCommandPool;
struct VkFence;
struct VkSemaphore;
struct VkBuffer;
struct VkDeviceMemory;

class VulkanPresetRenderer final {
public:
    VulkanPresetRenderer();
    ~VulkanPresetRenderer();

    // Non-copyable
    VulkanPresetRenderer(const VulkanPresetRenderer&) = delete;
    VulkanPresetRenderer& operator=(const VulkanPresetRenderer&) = delete;

    bool initialize(ANativeWindow* window, AAssetManager* assets, const char* presetId);
    void resize(uint32_t width, uint32_t height);
    void render(const float* monoPcm, size_t pcmCount,
                const float* bands, size_t bandCount,
                const float* spectrum, size_t spectrumCount,
                float intensity, int32_t sampleRateHz, int64_t frameTimeNanos);
    void release();

private:
    // ── Vulkan core objects ──────────────────────────────────
    VkInstance*       instance_       = nullptr;
    VkPhysicalDevice  physicalDevice_ = nullptr;
    VkDevice*         device_         = nullptr;
    VkSurfaceKHR*     surface_        = nullptr;
    VkSwapchainKHR*   swapchain_      = nullptr;

    uint32_t          physicalDeviceQueueFamilyIndex_ = 0;
    uint32_t          graphicsQueueFamilyIndex_       = 0;
    uint32_t          presentQueueFamilyIndex_        = 0;

    VkQueue           graphicsQueue_ = nullptr;
    VkQueue           presentQueue_  = nullptr;

    // ── Swapchain state ──────────────────────────────────────
    uint32_t          width_           = 0;
    uint32_t          height_          = 0;
    uint32_t          imageCount_      = 0;
    VkFormat          swapchainFormat_ = VK_FORMAT_B8G8R8A8_UNORM;

    // imageViews_[i] corresponds to swapchain image i
    VkImageView*      imageViews_      = nullptr;

    // ── Render pass ──────────────────────────────────────────
    VkRenderPass*     renderPass_      = nullptr;
    VkFramebuffer*    framebuffers_    = nullptr;

    // ── Graphics pipeline (one pipeline per preset) ──────────
    VkPipeline*       graphicsPipeline_ = nullptr;
    VkPipelineLayout* pipelineLayout_   = nullptr;
    VkDescriptorSetLayout* descriptorSetLayout_ = nullptr;

    // ── Descriptor pool & set ────────────────────────────────
    VkDescriptorPool*   descriptorPool_ = nullptr;
    VkDescriptorSet*    descriptorSet_  = nullptr;

    // ── Spectrum SSBO (set 0, binding 0) ────────────────────
    VkBuffer*         spectrumBuffer_         = nullptr;
    VkDeviceMemory*   spectrumBufferMemory_   = nullptr;

    // Staging buffer for CPU→GPU spectrum upload (persistent mapped)
    VkBuffer*         spectrumStagingBuffer_  = nullptr;
    VkDeviceMemory*   spectrumStagingMemory_  = nullptr;

    // ── Time UBO (set 0, binding 1, liquid_ferrofluid only) ─
    VkBuffer*         timeUniformBuffer_      = nullptr;
    VkDeviceMemory*   timeUniformMemory_      = nullptr;
    float*            timeUniformMapped_      = nullptr;

    // ── Command pool + buffers ───────────────────────────────
    VkCommandPool*    commandPool_     = nullptr;
    VkCommandBuffer*  commandBuffers_  = nullptr;

    // ── Sync primitives ──────────────────────────────────────
    VkSemaphore*      imageAvailableSemaphores_ = nullptr;
    VkSemaphore*      renderFinishedSemaphores_ = nullptr;
    VkFence*          inFlightFences_           = nullptr;

    // Transient one-off command buffer for uniform uploads
    VkCommandBuffer   transientCommandBuffer_ = nullptr;
    VkFence           transientFence_         = nullptr;

    // ── Frame index for double-buffering ─────────────────────
    uint32_t          currentFrame_ = 0;

    // ── Resources ────────────────────────────────────────────
    ANativeWindow*    window_         = nullptr;
    AAssetManager*    assetManager_   = nullptr;

    // ── Preset selection ─────────────────────────────────────
    // 0 = nebula_tunnel, 1 = liquid_ferrofluid, 2 = synthwave_horizon, 3 = particle_ocean
    uint32_t          presetIndex_ = 0;
    bool              initialized_ = false;

    // ── Audio-reactive state (persisted across frames) ───────
    float             smoothedBeat_     = 0.0f;
    float             smoothedGain_     = 1.0f;
    float             smoothedIntensity_= 0.0f;
    double            elapsedTime_      = 0.0;
    int64_t           lastFrameTimeNanos_ = 0;

    // ── Private helpers ──────────────────────────────────────
    void selectPhysicalDevice();
    void createDevice();
    void createSurface();
    void createSwapchain();
    void createImageViews();
    void createRenderPass();
    void createDescriptorSetLayout();
    void createGraphicsPipeline();
    void createDescriptorPool();
    void allocateDescriptorSet();
    void createSpectrumBuffer();
    void createTimeUniformBuffer();
    void createCommandPool();
    void createCommandBuffers();
    void createSyncPrimitives();

    VkResult recreateSwapchain();
    void    updateDescriptorSet();
    void    recordCommandBuffer(VkCommandBuffer cmd, uint32_t imageIndex);
    void    uploadSpectrum(const float* data, size_t count);
    void    uploadTimeUniform(float time);

    VkShaderModule loadShaderModule(const char* assetName);

    void transitionImageLayout(VkImage image, VkImageLayout oldLayout, VkImageLayout newLayout,
                               VkCommandBuffer cmd);

    void cleanup();

    static const char* presetNameToAsset(uint32_t index, bool isFragment);
};
