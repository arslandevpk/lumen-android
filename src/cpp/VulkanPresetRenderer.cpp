#include "VulkanPresetRenderer.h"
#include "AudioDspProcessor.h"
#include <android/asset_manager_jni.h>

#include <android/log.h>
#include <android/native_window_jni.h>
#include <vulkan/vulkan.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

static const char *TAG = "lumen_vulkan";
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

// ── Spectral constants ──────────────────────────────────────────
static constexpr size_t MAX_SPECTRUM_SIZE = 128;
static constexpr size_t SPECTRUM_BUFFER_BYTES =
    MAX_SPECTRUM_SIZE * sizeof(float);

// ── Preset shader asset names ───────────────────────────────────
static const char *PRESET_VERT[] = {
    "vulkan/fullscreen.vert.spv",
    "vulkan/fullscreen.vert.spv",
    "vulkan/fullscreen.vert.spv",
    "vulkan/particle_ocean.vert.spv",
    "vulkan/fullscreen.vert.spv",
    "vulkan/fullscreen.vert.spv",
};
static const char *PRESET_FRAG[] = {
    "vulkan/nebula_tunnel.frag.spv",
    "vulkan/liquid_ferrofluid.frag.spv",
    "vulkan/synthwave_horizon.frag.spv",
    "vulkan/particle_ocean.frag.spv",
    "vulkan/hyperspace.frag.spv",
    "vulkan/hyperspace.frag.spv",
};

// ── Constructor / Destructor ────────────────────────────────────

VulkanPresetRenderer::VulkanPresetRenderer() = default;

VulkanPresetRenderer::~VulkanPresetRenderer() { cleanup(); }
static void check(VkResult r) {
  if (r != VK_SUCCESS)
    throw std::runtime_error("Vulkan result " + std::to_string(r));
}
void VulkanPresetRenderer::dropSwap() {
  if (hyper()) dropHistory();
  for (auto f : framebuffers_)
    vkDestroyFramebuffer(device_, f, nullptr);
  for (auto v : imageViews_)
    vkDestroyImageView(device_, v, nullptr);
  for (auto s : finished)
    vkDestroySemaphore(device_, s, nullptr);
  finished.clear();
  framebuffers_.clear();
  imageViews_.clear();
  vkDestroyShaderModule(device_, vertModule, nullptr);
  vertModule = {};
  vkDestroyShaderModule(device_, fragModule, nullptr);
  fragModule = {};
  vkDestroyPipeline(device_, graphicsPipeline_, nullptr);
  graphicsPipeline_ = {};
  vkDestroyPipelineLayout(device_, pipelineLayout_, nullptr);
  pipelineLayout_ = {};
  vkDestroyRenderPass(device_, renderPass_, nullptr);
  renderPass_ = {};
  vkDestroySwapchainKHR(device_, swapchain_, nullptr);
  swapchain_ = {};
}
void VulkanPresetRenderer::cleanup() {
  initialized_ = false;
  dirty = true;
  if (device_) {
    vkDeviceWaitIdle(device_);
    vkDestroyCommandPool(device_, commandPool_, nullptr);
    commandPool_ = {};
    dropSwap();
    vkDestroyFence(device_, fence, nullptr);
    fence = {};
    vkDestroySemaphore(device_, available, nullptr);
    available = {};
    vkDestroyDescriptorPool(device_, descriptorPool_, nullptr);
    descriptorPool_ = {};
    vkDestroyDescriptorSetLayout(device_, descriptorSetLayout_, nullptr);
    descriptorSetLayout_ = {};
    for (auto b : {&vertices, &timeGPU, &spectrumGPU}) {
      if (b->mapped)
        vkUnmapMemory(device_, b->memory);
      vkDestroyBuffer(device_, b->handle, nullptr);
      vkFreeMemory(device_, b->memory, nullptr);
      *b = {};
    }
    vkDestroyDevice(device_, nullptr);
    device_ = {};
  }
  if (surface_)
    vkDestroySurfaceKHR(instance_, surface_, nullptr);
  if (instance_)
    vkDestroyInstance(instance_, nullptr);
  if (window_)
    ANativeWindow_release(window_);
  window_ = nullptr;
  instance_ = {};
  surface_ = {};
}
void VulkanPresetRenderer::allocate(Buffer &b, VkDeviceSize size,
                                    VkBufferUsageFlags usage) {
  VkBufferCreateInfo ci{};
  ci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
  ci.size = size;
  ci.usage = usage;
  check(vkCreateBuffer(device_, &ci, nullptr, &b.handle));
  VkMemoryRequirements req;
  vkGetBufferMemoryRequirements(device_, b.handle, &req);
  VkPhysicalDeviceMemoryProperties props;
  vkGetPhysicalDeviceMemoryProperties(physicalDevice_, &props);
  constexpr unsigned flags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                             VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
  for (unsigned i = 0; i < props.memoryTypeCount; i++) {
    if ((req.memoryTypeBits & (1u << i)) &&
        (props.memoryTypes[i].propertyFlags & flags) == flags) {
      VkMemoryAllocateInfo mi{};
      mi.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
      mi.memoryTypeIndex = i;
      mi.allocationSize = req.size;
      check(vkAllocateMemory(device_, &mi, nullptr, &b.memory));
      check(vkBindBufferMemory(device_, b.handle, b.memory, 0));
      check(vkMapMemory(device_, b.memory, 0, size, 0, &b.mapped));
      return;
    }
  }
  throw std::runtime_error("No coherent host memory");
}
void VulkanPresetRenderer::selectPhysicalDevice() {
  uint32_t gpuCount = 0;
  check(vkEnumeratePhysicalDevices(instance_, &gpuCount, nullptr));
  if (gpuCount == 0) {
    LOGE("selectPhysicalDevice: no GPUs found");
    throw std::runtime_error("No Vulkan physical devices");
  }

  std::vector<VkPhysicalDevice> devices(gpuCount);
  check(vkEnumeratePhysicalDevices(instance_, &gpuCount, devices.data()));

  for (VkPhysicalDevice pd : devices) {
    uint32_t queueCount = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(pd, &queueCount, nullptr);
    if (queueCount == 0)
      continue;

    std::vector<VkQueueFamilyProperties> queues(queueCount);
    vkGetPhysicalDeviceQueueFamilyProperties(pd, &queueCount, queues.data());

    for (uint32_t q = 0; q < queueCount; ++q) {
      if ((queues[q].queueFlags & VK_QUEUE_GRAPHICS_BIT)) {
        // Check surface support
        VkBool32 presentSupport = VK_FALSE;
        check(vkGetPhysicalDeviceSurfaceSupportKHR(pd, q, surface_,
                                                   &presentSupport));
        if (presentSupport) {
          physicalDevice_ = pd;
          graphicsQueueFamilyIndex_ = q;
          return;
        }
      }
    }
  }
  LOGE("selectPhysicalDevice: no suitable GPU found");
  throw std::runtime_error("No GPU with graphics+present queue");
}

// ── createDevice() ─────────────────────────────────────────────

void VulkanPresetRenderer::createDevice() {
  float queuePriority = 1.0f;
  VkDeviceQueueCreateInfo queueCI = {};
  queueCI.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
  queueCI.queueFamilyIndex = graphicsQueueFamilyIndex_;
  queueCI.queueCount = 1;
  queueCI.pQueuePriorities = &queuePriority;

  VkDeviceCreateInfo deviceCI = {};
  deviceCI.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
  deviceCI.queueCreateInfoCount = 1;
  deviceCI.pQueueCreateInfos = &queueCI;

  const char *ext = VK_KHR_SWAPCHAIN_EXTENSION_NAME;
  deviceCI.enabledExtensionCount = 1;
  deviceCI.ppEnabledExtensionNames = &ext;
  if (vkCreateDevice(physicalDevice_, &deviceCI, nullptr, &device_) !=
      VK_SUCCESS) {
    LOGE("createDevice: vkCreateDevice failed");
    throw std::runtime_error("vkCreateDevice failed");
  }

  vkGetDeviceQueue(device_, graphicsQueueFamilyIndex_, 0, &graphicsQueue_);
}

// ── createSurface() ────────────────────────────────────────────

void VulkanPresetRenderer::createSurface() {
  VkAndroidSurfaceCreateInfoKHR sci = {};
  sci.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
  sci.window = window_;

  if (vkCreateAndroidSurfaceKHR(instance_, &sci, nullptr, &surface_) !=
      VK_SUCCESS) {
    LOGE("createSurface: vkCreateAndroidSurfaceKHR failed");
    throw std::runtime_error("vkCreateAndroidSurfaceKHR failed");
  }
}

// ── createSwapchain() ──────────────────────────────────────────

void VulkanPresetRenderer::createSwapchain() {
  VkSurfaceCapabilitiesKHR caps;
  check(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physicalDevice_, surface_,
                                                  &caps));

  uint32_t formatCount = 0;
  check(vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice_, surface_,
                                             &formatCount, nullptr));
  std::vector<VkSurfaceFormatKHR> formats(formatCount);
  check(vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice_, surface_,
                                             &formatCount, formats.data()));

  // Pick format: prefer XR8888, fall back to first available
  if (!formatCount)
    throw std::runtime_error("No formats");
  VkSurfaceFormatKHR surfaceFormat = formats[0];
  for (const auto &f : formats) {
    if (f.format == VK_FORMAT_B8G8R8A8_UNORM) {
      surfaceFormat = f;
      break;
    }
  }
  swapchainFormat_ = surfaceFormat.format;

  // Present mode: MAILBOX (triple-buffer, no tearing) if available
  uint32_t presentModeCount = 0;
  check(vkGetPhysicalDeviceSurfacePresentModesKHR(physicalDevice_, surface_,
                                                  &presentModeCount, nullptr));
  std::vector<VkPresentModeKHR> presentModes(presentModeCount);
  check(vkGetPhysicalDeviceSurfacePresentModesKHR(
      physicalDevice_, surface_, &presentModeCount, presentModes.data()));

  VkPresentModeKHR presentMode = VK_PRESENT_MODE_FIFO_KHR;
  for (VkPresentModeKHR pm : presentModes) {
    if (pm == VK_PRESENT_MODE_MAILBOX_KHR) {
      presentMode = pm;
      break;
    }
  }

  // Image count: request caps.minImageCount + 1, clamped to max
  uint32_t desiredImages = caps.minImageCount + 1;
  if (caps.maxImageCount > 0 && desiredImages > caps.maxImageCount)
    desiredImages = caps.maxImageCount;

  // Dimensions: clamp to supported range
  VkExtent2D extent = caps.currentExtent;
  if (extent.width == 0xFFFFFFFFU) {
    extent.width = std::max(caps.minImageExtent.width,
                            std::min(caps.maxImageExtent.width, width_));
    extent.height = std::max(caps.minImageExtent.height,
                             std::min(caps.maxImageExtent.height, height_));
  }

  if (!extent.width || !extent.height)
    return;
  VkSwapchainCreateInfoKHR sci = {};
  sci.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR;
  sci.surface = surface_;
  sci.minImageCount = desiredImages;
  sci.imageFormat = swapchainFormat_;
  sci.imageColorSpace = surfaceFormat.colorSpace;
  sci.imageExtent = extent;
  sci.imageArrayLayers = 1;
  sci.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;

  sci.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
  width_ = extent.width;
  height_ = extent.height;
  sci.preTransform = caps.currentTransform;
  sci.compositeAlpha = static_cast<VkCompositeAlphaFlagBitsKHR>(
      caps.supportedCompositeAlpha & -caps.supportedCompositeAlpha);
  sci.presentMode = presentMode;
  sci.clipped = VK_TRUE;

  if (swapchain_)
    vkDestroySwapchainKHR(device_, swapchain_, nullptr);

  if (vkCreateSwapchainKHR(device_, &sci, nullptr, &swapchain_) != VK_SUCCESS) {
    LOGE("createSwapchain: vkCreateSwapchainKHR failed");
    throw std::runtime_error("vkCreateSwapchainKHR failed");
  }
  check(vkGetSwapchainImagesKHR(device_, swapchain_, &imageCount_, nullptr));
  LOGI("Swapchain created: %dx%d, %d images", static_cast<int>(extent.width),
       static_cast<int>(extent.height), static_cast<int>(imageCount_));
}

// ── createImageViews() ─────────────────────────────────────────

void VulkanPresetRenderer::createImageViews() {
  std::vector<VkImage> images(imageCount_);
  check(vkGetSwapchainImagesKHR(device_, swapchain_, &imageCount_,
                                images.data()));

  imageViews_.resize(imageCount_);
  for (uint32_t i = 0; i < imageCount_; ++i) {
    VkImageViewCreateInfo ci = {};
    ci.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    ci.image = images[i];
    ci.viewType = VK_IMAGE_VIEW_TYPE_2D;
    ci.format = swapchainFormat_;
    ci.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    ci.subresourceRange.baseMipLevel = 0;
    ci.subresourceRange.levelCount = 1;
    ci.subresourceRange.baseArrayLayer = 0;
    ci.subresourceRange.layerCount = 1;

    if (vkCreateImageView(device_, &ci, nullptr, &imageViews_[i]) != VK_SUCCESS)
      throw std::runtime_error("vkCreateImageView failed");
  }
}

// ── createRenderPass() ─────────────────────────────────────────

void VulkanPresetRenderer::createRenderPass() {
  VkAttachmentDescription colorAttachment = {};
  colorAttachment.format = swapchainFormat_;
  colorAttachment.samples = VK_SAMPLE_COUNT_1_BIT;
  colorAttachment.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
  colorAttachment.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
  colorAttachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
  colorAttachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
  colorAttachment.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
  colorAttachment.finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;

  VkAttachmentReference colorRef = {};
  colorRef.attachment = 0;
  colorRef.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;

  VkSubpassDescription subpass = {};
  subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
  subpass.colorAttachmentCount = 1;
  subpass.pColorAttachments = &colorRef;

  VkRenderPassCreateInfo rpci = {};
  rpci.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
  rpci.attachmentCount = 1;
  rpci.pAttachments = &colorAttachment;
  rpci.subpassCount = 1;
  rpci.pSubpasses = &subpass;

  if (vkCreateRenderPass(device_, &rpci, nullptr, &renderPass_) != VK_SUCCESS)
    throw std::runtime_error("vkCreateRenderPass failed");

  if (hyper()) {
    colorAttachment.finalLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    check(vkCreateRenderPass(device_, &rpci, nullptr, &historyPass));
    createHistory();
  }
  // Also create framebuffers (may be recreated on resize)
  framebuffers_.resize(imageCount_);
  std::vector<VkImage> images(imageCount_);
  check(vkGetSwapchainImagesKHR(device_, swapchain_, &imageCount_,
                                images.data()));

  for (uint32_t i = 0; i < imageCount_; ++i) {
    VkFramebufferCreateInfo fci = {};
    fci.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
    fci.renderPass = renderPass_;
    fci.attachmentCount = 1;
    fci.pAttachments = &imageViews_[i];
    fci.width = width_;
    fci.height = height_;
    fci.layers = 1;

    if (vkCreateFramebuffer(device_, &fci, nullptr, &framebuffers_[i]) !=
        VK_SUCCESS)
      throw std::runtime_error("vkCreateFramebuffer failed");
  }
}

// ── createDescriptorSetLayout() ────────────────────────────────
// Binding 0: Spectrum SSBO (all presets)
// Binding 1: Time UBO (liquid_ferrofluid only, but declared for all pipelines)

void VulkanPresetRenderer::createDescriptorSetLayout() {
  VkDescriptorSetLayoutBinding bindings[2];
  memset(bindings, 0, sizeof(bindings));

  bindings[0].binding = 0;
  bindings[0].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
  bindings[0].descriptorCount = 1;
  bindings[0].stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;

  bindings[1].binding = 1;
  bindings[1].descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
  bindings[1].descriptorCount = 1;
  bindings[1].stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;

  VkDescriptorSetLayoutCreateInfo ci = {};
  ci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
  ci.bindingCount = 2;
  if (hyper()) {
    bindings[0] = {2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1,
                   VK_SHADER_STAGE_FRAGMENT_BIT, nullptr};
    ci.bindingCount = 1;
  }
  ci.pBindings = bindings;

  if (vkCreateDescriptorSetLayout(device_, &ci, nullptr,
                                  &descriptorSetLayout_) != VK_SUCCESS)
    throw std::runtime_error("vkCreateDescriptorSetLayout failed");
}

// ── loadShaderModule() ─────────────────────────────────────────

VkShaderModule VulkanPresetRenderer::loadShaderModule(const char *assetName) {
  AAsset *asset =
      AAssetManager_open(assetManager_, assetName, AASSET_MODE_BUFFER);
  if (!asset) {
    LOGE("loadShaderModule: cannot open asset %s", assetName);
    throw std::runtime_error(std::string("Cannot open shader asset: ") +
                             assetName);
  }
  const void *data = AAsset_getBuffer(asset);
  size_t length = AAsset_getLength(asset);
  if (!data || length == 0 || length % 4 ||
      reinterpret_cast<uintptr_t>(data) % 4) {
    AAsset_close(asset);
    throw std::runtime_error(std::string("Empty shader asset: ") + assetName);
  }

  VkShaderModuleCreateInfo ci = {};
  ci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
  ci.codeSize = static_cast<uint32_t>(length);
  ci.pCode = static_cast<const uint32_t *>(data);
  VkShaderModule module;
  VkResult res = vkCreateShaderModule(device_, &ci, nullptr, &module);
  AAsset_close(asset);
  if (res != VK_SUCCESS) {
    LOGE("loadShaderModule: vkCreateShaderModule failed for %s", assetName);
    throw std::runtime_error(std::string("vkCreateShaderModule failed: ") +
                             assetName);
  }
  LOGI("Loaded shader: %s (%zu bytes)", assetName, length);
  return module;
}

// ── createGraphicsPipeline() ───────────────────────────────────

void VulkanPresetRenderer::createGraphicsPipeline() {
  // Load vertex + fragment SPIR-V
  vertModule = loadShaderModule(PRESET_VERT[presetIndex_]);
  fragModule = loadShaderModule(PRESET_FRAG[presetIndex_]);

  VkPipelineShaderStageCreateInfo vertStage = {};
  vertStage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
  vertStage.stage = VK_SHADER_STAGE_VERTEX_BIT;
  vertStage.module = vertModule;
  vertStage.pName = "main";

  VkPipelineShaderStageCreateInfo fragStage = {};
  fragStage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
  fragStage.stage = VK_SHADER_STAGE_FRAGMENT_BIT;
  fragStage.module = fragModule;
  fragStage.pName = "main";

  VkPipelineShaderStageCreateInfo stages[] = {vertStage, fragStage};

  VkPipelineVertexInputStateCreateInfo vertexInput = {};
  vertexInput.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
  vertexInput.vertexBindingDescriptionCount = 0;
  vertexInput.vertexAttributeDescriptionCount = 0;

  VkVertexInputBindingDescription binding{0, 8, VK_VERTEX_INPUT_RATE_VERTEX};
  VkVertexInputAttributeDescription attr{0, 0, VK_FORMAT_R32G32_SFLOAT, 0};
  if (presetIndex_ != 3) {
    vertexInput.vertexBindingDescriptionCount =
        vertexInput.vertexAttributeDescriptionCount = 1;
    vertexInput.pVertexBindingDescriptions = &binding;
    vertexInput.pVertexAttributeDescriptions = &attr;
  }
  VkPipelineInputAssemblyStateCreateInfo inputAssembly = {};
  inputAssembly.sType =
      VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
  inputAssembly.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;

  // Viewport + scissor (set to cover entire framebuffer)
  VkViewport viewport = {};
  viewport.x = 0;
  viewport.y = 0;
  viewport.width = static_cast<float>(width_);
  viewport.height = static_cast<float>(height_);
  viewport.minDepth = 0.0f;
  viewport.maxDepth = 1.0f;

  VkRect2D scissor = {};
  scissor.extent.width = width_;
  scissor.extent.height = height_;

  VkPipelineViewportStateCreateInfo viewportState = {};
  viewportState.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
  viewportState.viewportCount = 1;
  viewportState.pViewports = &viewport;
  viewportState.scissorCount = 1;
  viewportState.pScissors = &scissor;

  VkPipelineRasterizationStateCreateInfo raster = {};
  raster.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
  raster.polygonMode = VK_POLYGON_MODE_FILL;
  raster.lineWidth = 1.0f;

  VkPipelineMultisampleStateCreateInfo multisample = {};
  multisample.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
  multisample.sampleShadingEnable = VK_FALSE;
  multisample.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;

  VkPipelineColorBlendAttachmentState blend = {};
  blend.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                         VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;
  if (hyper()) {
    blend.blendEnable = VK_TRUE;
    blend.srcColorBlendFactor = VK_BLEND_FACTOR_SRC_ALPHA;
    blend.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
    blend.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE;
  }

  VkPipelineColorBlendStateCreateInfo blendState = {};
  blendState.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
  blendState.attachmentCount = 1;
  blendState.pAttachments = &blend;

  // Push constants: 16 bytes (vec4) in fragment stage
  VkPushConstantRange pushRange = {};
  pushRange.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
  pushRange.offset = 0;
  pushRange.size = 24;

  VkPipelineLayoutCreateInfo ppci = {};
  ppci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
  ppci.setLayoutCount = 1;
  ppci.pSetLayouts = &descriptorSetLayout_;
  ppci.pushConstantRangeCount = 1;
  ppci.pPushConstantRanges = &pushRange;

  if (vkCreatePipelineLayout(device_, &ppci, nullptr, &pipelineLayout_) !=
      VK_SUCCESS)
    throw std::runtime_error("vkCreatePipelineLayout failed");

  VkGraphicsPipelineCreateInfo pci = {};
  pci.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
  pci.stageCount = 2;
  pci.pStages = stages;
  pci.pVertexInputState = &vertexInput;
  pci.pInputAssemblyState = &inputAssembly;
  pci.pViewportState = &viewportState;
  pci.pRasterizationState = &raster;
  pci.pMultisampleState = &multisample;
  pci.pColorBlendState = &blendState;
  pci.layout = pipelineLayout_;
  pci.renderPass = renderPass_;
  pci.subpass = 0;

  if (vkCreateGraphicsPipelines(device_, VK_NULL_HANDLE, 1, &pci, nullptr,
                                &graphicsPipeline_) != VK_SUCCESS)
    throw std::runtime_error("vkCreateGraphicsPipelines failed");

  vkDestroyShaderModule(device_, vertModule, nullptr);
  vkDestroyShaderModule(device_, fragModule, nullptr);

  vertModule = {};
  fragModule = {};
  LOGI("Graphics pipeline created for preset %d", presetIndex_);
}

// ── createDescriptorPool() / allocateDescriptorSet() ───────────

void VulkanPresetRenderer::createDescriptorPool() {
  VkDescriptorPoolSize poolSizes[] = {
      {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1},
      {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1},
      {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 2},
  };
  VkDescriptorPoolCreateInfo ci = {};
  ci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
  ci.poolSizeCount = hyper() ? 3 : 2;
  ci.pPoolSizes = poolSizes;
  ci.maxSets = hyper() ? 2 : 1;

  if (vkCreateDescriptorPool(device_, &ci, nullptr, &descriptorPool_) !=
      VK_SUCCESS)
    throw std::runtime_error("vkCreateDescriptorPool failed");
}

void VulkanPresetRenderer::allocateDescriptorSet() {
  VkDescriptorSetAllocateInfo aii = {};
  aii.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
  aii.descriptorPool = descriptorPool_;
  aii.descriptorSetCount = 1;

  aii.pSetLayouts = &descriptorSetLayout_;
  if (hyper()) check(vkAllocateDescriptorSets(device_, &aii, &otherSet));
  if (vkAllocateDescriptorSets(device_, &aii, &descriptorSet_) != VK_SUCCESS)
    throw std::runtime_error("vkAllocateDescriptorSets failed");
}

// ── createCommandPool() ────────────────────────────────────────

void VulkanPresetRenderer::createCommandPool() {
  VkCommandPoolCreateInfo ci = {};
  ci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
  ci.queueFamilyIndex = graphicsQueueFamilyIndex_;
  ci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;

  if (vkCreateCommandPool(device_, &ci, nullptr, &commandPool_) != VK_SUCCESS)
    throw std::runtime_error("vkCreateCommandPool failed");
}

// ── recordCommandBuffer() ──────────────────────────────────────

void VulkanPresetRenderer::recordCommandBuffer(VkCommandBuffer cmd,
                                               uint32_t imageIndex) {
  VkCommandBufferBeginInfo beginInfo = {};
  beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
  check(vkBeginCommandBuffer(cmd, &beginInfo));

  // Start render pass
  VkClearValue clearColor = {{{0.0f, 0.0f, 0.0f, 1.0f}}};
  VkRenderPassBeginInfo rpBegin = {};
  rpBegin.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
  rpBegin.renderPass = renderPass_;
  rpBegin.framebuffer = framebuffers_[imageIndex];
  rpBegin.renderArea.extent.width = width_;
  rpBegin.renderArea.extent.height = height_;
  rpBegin.clearValueCount = 1;
  rpBegin.pClearValues = &clearColor;
  vkCmdPushConstants(cmd, pipelineLayout_, VK_SHADER_STAGE_FRAGMENT_BIT, 16, 8, mixColors);
  if (hyper()) {
    drawHyper(cmd, rpBegin);
    check(vkEndCommandBuffer(cmd));
    return;
  }
  vkCmdBeginRenderPass(cmd, &rpBegin, VK_SUBPASS_CONTENTS_INLINE);

  vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, graphicsPipeline_);
  vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout_,
                          0, 1, &descriptorSet_, 0, nullptr);

  // Push constants: [beat, gain, intensity, elapsed]
  float pushData[4] = {
      smoothedBeat_,
      smoothedGain_,
      smoothedIntensity_,
      static_cast<float>(elapsedTime_),
  };
  vkCmdPushConstants(cmd, pipelineLayout_, VK_SHADER_STAGE_FRAGMENT_BIT, 0, 16,
                     pushData);

  if (presetIndex_ != 3) {
    VkDeviceSize offset = 0;
    vkCmdBindVertexBuffers(cmd, 0, 1, &vertices.handle, &offset);
  }
  vkCmdDraw(cmd, 4, 1, 0, 0);

  vkCmdEndRenderPass(cmd);
  check(vkEndCommandBuffer(cmd));
}

// ── updateDescriptorSet() ──────────────────────────────────────

void VulkanPresetRenderer::updateDescriptorSet() {
  VkWriteDescriptorSet writes[2];
  memset(writes, 0, sizeof(writes));

  // Binding 0: Spectrum SSBO
  VkDescriptorBufferInfo spectrumInfo = {};
  spectrumInfo.buffer = spectrumGPU.handle;
  spectrumInfo.offset = 0;
  spectrumInfo.range = SPECTRUM_BUFFER_BYTES;

  writes[0].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
  writes[0].dstSet = descriptorSet_;
  writes[0].dstBinding = 0;
  writes[0].descriptorCount = 1;
  writes[0].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
  writes[0].pBufferInfo = &spectrumInfo;

  // Binding 1: Time UBO
  VkDescriptorBufferInfo timeInfo = {};
  timeInfo.buffer = timeGPU.handle;
  timeInfo.offset = 0;
  timeInfo.range = 256;

  writes[1].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
  writes[1].dstSet = descriptorSet_;
  writes[1].dstBinding = 1;
  writes[1].descriptorCount = 1;
  writes[1].descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
  writes[1].pBufferInfo = &timeInfo;

  vkUpdateDescriptorSets(device_, 2, writes, 0, nullptr);
}

void VulkanPresetRenderer::buildSwap() {
  check(vkDeviceWaitIdle(device_));
  dropSwap();
  createSwapchain();
  if (!swapchain_)
    return;
  createImageViews();
  createRenderPass();
  createGraphicsPipeline();
  finished.resize(imageCount_);
  VkSemaphoreCreateInfo sem{};
  sem.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
  for (auto &s : finished)
    check(vkCreateSemaphore(device_, &sem, nullptr, &s));
  dirty = false;
}
bool VulkanPresetRenderer::initialize(ANativeWindow *window,
                                      AAssetManager *assets,
                                      const char *presetId) {

  if (!window || !assets || instance_)
    return false;
  window_ = window;
  assetManager_ = assets;
  ANativeWindow_acquire(window);
  presetIndex_ = !presetId                        ? 0
                 : strstr(presetId, "ferrofluid") ? 1
                 : strstr(presetId, "synthwave")  ? 2
                 : strstr(presetId, "particle")   ? 3
                 : strstr(presetId, "hyperspace") ? 4
                 : strstr(presetId, "hyper_k")    ? 5
                                                  : 0;
  width_ = std::max(0, ANativeWindow_getWidth(window));
  height_ = std::max(0, ANativeWindow_getHeight(window));
  try {
    const char *ext[] = {VK_KHR_SURFACE_EXTENSION_NAME,
                         VK_KHR_ANDROID_SURFACE_EXTENSION_NAME};
    VkInstanceCreateInfo ci{};
    ci.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ci.enabledExtensionCount = 2;
    ci.ppEnabledExtensionNames = ext;
    check(vkCreateInstance(&ci, nullptr, &instance_));
    createSurface();
    selectPhysicalDevice();
    createDevice();
    createDescriptorSetLayout();
    createDescriptorPool();
    allocateDescriptorSet();
    allocate(spectrumGPU, 512, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
    allocate(timeGPU, 256, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
    allocate(vertices, hyper() ? 32 + 480 * 6 * 8 : 32, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
    const float quad[] = {0, 0, 1, 0, 0, 1, 1, 1};
    memcpy(vertices.mapped, quad, sizeof quad);
    if (!hyper()) updateDescriptorSet();
    createCommandPool();
    VkCommandBufferAllocateInfo ai{};
    ai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    ai.commandPool = commandPool_;
    ai.commandBufferCount = 1;
    check(vkAllocateCommandBuffers(device_, &ai, &cmd));
    VkFenceCreateInfo fi{};
    fi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    fi.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    check(vkCreateFence(device_, &fi, nullptr, &fence));
    VkSemaphoreCreateInfo si{};
    si.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
    check(vkCreateSemaphore(device_, &si, nullptr, &available));
    if (width_ && height_)
      buildSwap();
    initialized_ = true;
    return true;
  } catch (const std::exception &e) {
    LOGE("%s", e.what());
    cleanup();
    return false;
  }
}
void VulkanPresetRenderer::resize(uint32_t w, uint32_t h) {
  width_ = w;
  height_ = h;
  dirty = true;
}
void VulkanPresetRenderer::render(const float *monoPcm, size_t pcmCount,
                                  const float *bands, size_t bandCount,
                                  const float *spectrum, size_t spectrumCount,
                                  float intensity, int32_t sampleRateHz,
                                  int64_t frameTimeNanos) {

  if (!initialized_) throw std::runtime_error("Renderer inactive");
  if (!width_ || !height_)
    return;
  try {
    if (dirty)
      buildSwap();
    if (dirty)
      return;
    dsp.process(monoPcm, pcmCount, sampleRateHz);
    if (spectrum && spectrumCount)
      dsp.setExternalSpectrum(spectrum, spectrumCount);
    const float sensitivity = std::isfinite(intensity)
        ? 2.f * std::clamp(intensity, 0.f, 1.f) : 0.f;
    smoothedBeat_ = std::min(1.f, dsp.getBeatPulse() * sensitivity);
    smoothedGain_ = sensitivity;
    smoothedIntensity_ = std::min(1.f, dsp.getIntensity() * sensitivity);
    if (lastFrameTimeNanos_ > 0 && frameTimeNanos > lastFrameTimeNanos_)
      elapsedTime_ += (frameTimeNanos - lastFrameTimeNanos_) * 1e-9;
    lastFrameTimeNanos_ = frameTimeNanos;
    // Drop a late frame before acquiring an image or touching mapped data.
    // Persistent stalls are fatal and must reach the controller.
    const auto wait = vkWaitForFences(device_, 1, &fence, VK_TRUE, 50000000ULL);
    if (wait == VK_TIMEOUT) {
      if (++lateFrames_ >= 10)
        throw std::runtime_error("GPU fence timed out repeatedly");
      return;
    }
    lateFrames_ = 0;
    check(wait);
    uint32_t i;
    auto r = vkAcquireNextImageKHR(device_, swapchain_, 100000000, available,
                                   VK_NULL_HANDLE, &i);
    if (r == VK_TIMEOUT || r == VK_NOT_READY)
      return;
    if (r == VK_ERROR_OUT_OF_DATE_KHR) {
      dirty = true;
      return;
    }
    if (r == VK_SUBOPTIMAL_KHR)
      dirty = true;
    else
      check(r);
    memcpy(spectrumGPU.mapped, dsp.getSpectrum(), 512);
    float t = elapsedTime_;
    memcpy(timeGPU.mapped, &t, sizeof t);
    check(vkResetCommandBuffer(cmd, 0));
    recordCommandBuffer(cmd, i);
    VkPipelineStageFlags stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSubmitInfo si{};
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.waitSemaphoreCount = si.commandBufferCount = si.signalSemaphoreCount = 1;
    si.pWaitSemaphores = &available;
    si.pWaitDstStageMask = &stage;
    si.pCommandBuffers = &cmd;
    si.pSignalSemaphores = &finished[i];
    check(vkResetFences(device_, 1, &fence));
    check(vkQueueSubmit(graphicsQueue_, 1, &si, fence));
    metrics[0] += 1.f;
    metrics[1] = dsp.getGain();
    metrics[2] = smoothedBeat_;
    metrics[3] = smoothedIntensity_;
    metrics[4] = *std::max_element(dsp.getSpectrum(), dsp.getSpectrum() + 128);
    VkPresentInfoKHR pi{};
    pi.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
    pi.waitSemaphoreCount = pi.swapchainCount = 1;
    pi.pWaitSemaphores = &finished[i];
    pi.pSwapchains = &swapchain_;
    pi.pImageIndices = &i;
    r = vkQueuePresentKHR(graphicsQueue_, &pi);
    if (r == VK_ERROR_OUT_OF_DATE_KHR || r == VK_SUBOPTIMAL_KHR)
      dirty = true;
    else
      check(r);
  } catch (const std::exception &e) {
    LOGE("%s", e.what());
    throw;
  }
}
void VulkanPresetRenderer::release() { cleanup(); }
#include <new>
extern "C" JNIEXPORT jlong JNICALL Java_com_lumen_viz_ui_VulkanNative_create(
    JNIEnv *env, jobject thiz, jobject surface, jobject assetManager,
    jstring presetId) {

  if (!surface || !assetManager || !presetId)
    return 0;
  auto assets = AAssetManager_fromJava(env, assetManager);
  if (!assets)
    return 0;
  auto window = ANativeWindow_fromSurface(env, surface);
  if (!window)
    return 0;
  auto id = env->GetStringUTFChars(presetId, nullptr);
  auto r = new (std::nothrow) VulkanPresetRenderer;
  bool ok = id && r && r->initialize(window, assets, id);
  ANativeWindow_release(window);
  if (id)
    env->ReleaseStringUTFChars(presetId, id);
  if (!ok) {
    delete r;
    return 0;
  }
  return reinterpret_cast<jlong>(r);
}
extern "C" JNIEXPORT void JNICALL Java_com_lumen_viz_ui_VulkanNative_resize(
    JNIEnv *env, jobject thiz, jlong handle, jint width, jint height) {
  if (!handle)
    return;
  auto *r = reinterpret_cast<VulkanPresetRenderer *>(handle);
  r->resize(std::max(0, width), std::max(0, height));
}

extern "C" JNIEXPORT void JNICALL Java_com_lumen_viz_ui_VulkanNative_readMetrics(
    JNIEnv *env, jobject, jlong handle, jfloatArray output) {
  if (handle && output && env->GetArrayLength(output) >= 5)
    env->SetFloatArrayRegion(output, 0, 5,
        reinterpret_cast<VulkanPresetRenderer *>(handle)->metrics);
}

extern "C" JNIEXPORT void JNICALL Java_com_lumen_viz_ui_VulkanNative_render(
    JNIEnv *env, jobject thiz, jlong handle, jfloatArray monoPcm,
    jfloatArray bands, jfloatArray spectrum, jfloat intensity,
    jint sampleRateHz, jlong frameTimeNanos) {
  if (!handle)
    return;
  auto *r = reinterpret_cast<VulkanPresetRenderer *>(handle);

  const auto count = monoPcm ? env->GetArrayLength(monoPcm) : 0;
  const auto bins =
      spectrum ? std::min<jsize>(128, env->GetArrayLength(spectrum)) : 0;
  float levels[128]{};
  if (bins) {
    env->GetFloatArrayRegion(spectrum, 0, bins, levels);
    if (env->ExceptionCheck())
      return;
  }
  auto pcm = count ? env->GetFloatArrayElements(monoPcm, nullptr) : nullptr;
  if (count && !pcm)
    return;
  // Preserve the void JNI descriptor. Kotlin owns teardown after failure.
  bool failed = false;
  try {
    r->render(pcm, count, nullptr, 0, levels, bins, intensity, sampleRateHz,
              frameTimeNanos);
  } catch (...) {
    failed = true;
  }
  if (pcm)
    env->ReleaseFloatArrayElements(monoPcm, pcm, JNI_ABORT);
  if (failed && !env->ExceptionCheck()) {
    auto error = env->FindClass("java/lang/IllegalStateException");
    if (error)
      env->ThrowNew(error, "Vulkan frame failed; see lumen_vulkan log");
  }
}

extern "C" JNIEXPORT void JNICALL Java_com_lumen_viz_ui_VulkanNative_destroy(
    JNIEnv *env, jobject thiz, jlong handle) {
  if (!handle)
    return;
  auto *r = reinterpret_cast<VulkanPresetRenderer *>(handle);
  r->release();
  delete r;
}

extern "C" JNIEXPORT void JNICALL Java_com_lumen_viz_ui_VulkanNative_setMix(
    JNIEnv *, jobject, jlong handle, jint low, jint high) {
  if (auto *r = reinterpret_cast<VulkanPresetRenderer *>(handle)) {
    r->mixColors[0] = static_cast<uint32_t>(low);
    r->mixColors[1] = static_cast<uint32_t>(high);
  }
}
