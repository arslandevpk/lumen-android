#pragma once

#include <android/asset_manager.h>
#include <android/native_window.h>
#include <cstddef>
#include <cstdint>

#define VK_USE_PLATFORM_ANDROID_KHR
#include "AudioDspProcessor.h"
#include <vector>
#include <vulkan/vulkan.h>
class VulkanPresetRenderer final {
public:
  uint32_t mixColors[2]{};
  VulkanPresetRenderer();
  ~VulkanPresetRenderer();

  // Non-copyable
  VulkanPresetRenderer(const VulkanPresetRenderer &) = delete;
  VulkanPresetRenderer &operator=(const VulkanPresetRenderer &) = delete;

  bool initialize(ANativeWindow *window, AAssetManager *assets,
                  const char *presetId);
  void resize(uint32_t width, uint32_t height);
  void render(const float *monoPcm, size_t pcmCount, const float *bands,
              size_t bandCount, const float *spectrum, size_t spectrumCount,
              float intensity, int32_t sampleRateHz, int64_t frameTimeNanos);
  void release();
  // Render-thread only. Last successfully submitted frame, no PCM retained.
  float metrics[5]{};

private:
  bool hyper() const { return presetIndex_ >= 4; }
  struct History {
    VkImage image{};
    VkDeviceMemory memory{};
    VkImageView view{};
    VkFramebuffer framebuffer{};
  } history[2];
  VkRenderPass historyPass{};
  VkSampler sampler{};
  VkDescriptorSet otherSet{};
  unsigned readIndex = 0;
  bool fresh = true;
  float attenuated[3]{};
  double prevTime = 0;
  void createHistory();
  void dropHistory();
  void drawHyper(VkCommandBuffer command, VkRenderPassBeginInfo display);

  unsigned lateFrames_ = 0;
  AudioDSPProcessor dsp;
  VkInstance instance_{};
  VkPhysicalDevice physicalDevice_{};
  VkDevice device_{};
  VkSurfaceKHR surface_{};
  VkSwapchainKHR swapchain_{};
  VkQueue graphicsQueue_{};
  uint32_t graphicsQueueFamilyIndex_{}, width_{}, height_{}, imageCount_{};
  VkFormat swapchainFormat_{};
  std::vector<VkImageView> imageViews_;
  std::vector<VkFramebuffer> framebuffers_;
  std::vector<VkSemaphore> finished;
  VkSemaphore available{};
  VkFence fence{};
  VkCommandPool commandPool_{};
  VkCommandBuffer cmd{};
  VkRenderPass renderPass_{};
  VkPipeline graphicsPipeline_{};
  VkPipelineLayout pipelineLayout_{};
  VkDescriptorPool descriptorPool_{};
  VkDescriptorSet descriptorSet_{};
  VkDescriptorSetLayout descriptorSetLayout_{};
  VkShaderModule vertModule{}, fragModule{};
  struct Buffer {
    VkBuffer handle{};
    VkDeviceMemory memory{};
    void *mapped{};
  };
  Buffer spectrumGPU, timeGPU, vertices;
  void allocate(Buffer &, VkDeviceSize, VkBufferUsageFlags);
  void dropSwap();
  void buildSwap();
  bool dirty = true;
  ANativeWindow *window_ = nullptr;
  AAssetManager *assetManager_ = nullptr;

  // ── Preset selection ─────────────────────────────────────
  // 0 = nebula_tunnel, 1 = liquid_ferrofluid, 2 = synthwave_horizon, 3 =
  // particle_ocean
  uint32_t presetIndex_ = 0;
  bool initialized_ = false;

  // ── Audio-reactive state (persisted across frames) ───────
  float smoothedBeat_ = 0.0f;
  float smoothedGain_ = 1.0f;
  float smoothedIntensity_ = 0.0f;
  double elapsedTime_ = 0.0;
  int64_t lastFrameTimeNanos_ = 0;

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

  void createCommandPool();
  void updateDescriptorSet();
  void recordCommandBuffer(VkCommandBuffer, uint32_t);
  VkShaderModule loadShaderModule(const char *);
  void cleanup();
};
