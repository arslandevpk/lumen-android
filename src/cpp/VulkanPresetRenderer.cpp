#include "VulkanPresetRenderer.h"
#include "AudioDspProcessor.h"

#include <vulkan/vulkan.h>
#include <android/log.h>
#include <android/native_window_jni.h>

#include <algorithm>
#include <cstring>
#include <cmath>
#include <cstdio>
#include <stdexcept>
#include <vector>
#include <string>
#include <mutex>

static const char* TAG = "lumen_vulkan";
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

// ── Spectral constants ──────────────────────────────────────────
static constexpr size_t  MAX_SPECTRUM_SIZE    = 128;
static constexpr size_t  MAX_BANDS_SIZE       = 48;
static constexpr size_t  SPECTRUM_BUFFER_BYTES = MAX_SPECTRUM_SIZE * sizeof(float);
static constexpr uint32_t MAX_FRAMES_IN_FLIGHT = 2;

// ── Preset shader asset names ───────────────────────────────────
static const char* PRESET_VERT[4] = {
    "vulkan/fullscreen.vert.spv",
    "vulkan/fullscreen.vert.spv",
    "vulkan/fullscreen.vert.spv",
    "vulkan/particle_ocean.vert.spv",
};
static const char* PRESET_FRAG[4] = {
    "vulkan/nebula_tunnel.frag.spv",
    "vulkan/liquid_ferrofluid.frag.spv",
    "vulkan/synthwave_horizon.frag.spv",
    "vulkan/particle_ocean.frag.spv",
};

// ── Constructor / Destructor ────────────────────────────────────

VulkanPresetRenderer::VulkanPresetRenderer() = default;

VulkanPresetRenderer::~VulkanPresetRenderer() {
    cleanup();
}

// ── cleanup() – ordered destruction of all Vulkan objects ──────

void VulkanPresetRenderer::cleanup() {
    if (!device_) return;

    vkDeviceWaitIdle(*device_);

    if (transientFence_) {
        vkDestroyFence(*device_, transientFence_, nullptr);
        transientFence_ = nullptr;
    }

    for (uint32_t i = 0; i < imageCount_; ++i) {
        if (commandBuffers_)   vkFreeCommandBuffers(*device_, *commandPool_, 1, &commandBuffers_[i]);
        if (imageViews_)       vkDestroyImageView(*device_, imageViews_[i], nullptr);
        if (framebuffers_)     vkDestroyFramebuffer(*device_, framebuffers_[i], nullptr);
        if (imageAvailableSemaphores_) vkDestroySemaphore(*device_, imageAvailableSemaphores_[i], nullptr);
        if (renderFinishedSemaphores_) vkDestroySemaphore(*device_, renderFinishedSemaphores_[i], nullptr);
        if (inFlightFences_)   vkDestroyFence(*device_, inFlightFences_[i], nullptr);
    }

    delete[] commandBuffers_;   commandBuffers_   = nullptr;
    delete[] imageViews_;       imageViews_       = nullptr;
    delete[] framebuffers_;     framebuffers_     = nullptr;
    delete[] imageAvailableSemaphores_; imageAvailableSemaphores_ = nullptr;
    delete[] renderFinishedSemaphores_; renderFinishedSemaphores_ = nullptr;
    delete[] inFlightFences_;   inFlightFences_   = nullptr;

    if (commandPool_)   { vkDestroyCommandPool(*device_, *commandPool_, nullptr);   commandPool_   = nullptr; }
    if (descriptorPool_){ vkDestroyDescriptorPool(*device_, *descriptorPool_, nullptr); descriptorPool_ = nullptr; }
    if (descriptorSetLayout_) { vkDestroyDescriptorSetLayout(*device_, *descriptorSetLayout_, nullptr); descriptorSetLayout_ = nullptr; }
    if (pipelineLayout_){ vkDestroyPipelineLayout(*device_, *pipelineLayout_, nullptr); pipelineLayout_ = nullptr; }
    if (graphicsPipeline_){ vkDestroyPipeline(*device_, *graphicsPipeline_, nullptr); graphicsPipeline_ = nullptr; }
    if (renderPass_)    { vkDestroyRenderPass(*device_, *renderPass_, nullptr);    renderPass_    = nullptr; }
    if (swapchain_)     { vkDestroySwapchainKHR(*device_, *swapchain_, nullptr);   swapchain_     = nullptr; }

    if (spectrumBuffer_) {
        vkDestroyBuffer(*device_, *spectrumBuffer_, nullptr);
        vkFreeMemory(*device_, *spectrumBufferMemory_, nullptr);
        spectrumBuffer_ = nullptr;
        spectrumBufferMemory_ = nullptr;
    }
    if (spectrumStagingBuffer_) {
        vkDestroyBuffer(*device_, *spectrumStagingBuffer_, nullptr);
        vkFreeMemory(*device_, *spectrumStagingMemory_, nullptr);
        spectrumStagingBuffer_ = nullptr;
        spectrumStagingMemory_ = nullptr;
    }
    if (timeUniformBuffer_) {
        vkUnmapMemory(*device_, *timeUniformMemory_);
        vkDestroyBuffer(*device_, *timeUniformBuffer_, nullptr);
        vkFreeMemory(*device_, *timeUniformMemory_, nullptr);
        timeUniformBuffer_ = nullptr;
        timeUniformMemory_ = nullptr;
        timeUniformMapped_ = nullptr;
    }

    if (surface_) {
        vkDestroySurfaceKHR(*instance_, *surface_, nullptr);
        surface_ = nullptr;
    }

    if (device_) {
        vkDestroyDevice(*device_, nullptr);
        device_ = nullptr;
    }
    if (instance_) {
        vkDestroyInstance(*instance_, nullptr);
        instance_ = nullptr;
    }

    if (window_) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }

    assetManager_   = nullptr;
    initialized_    = false;
}

// ── selectPhysicalDevice() ─────────────────────────────────────
// Pick the first physical device that has a combined graphics+present queue.

void VulkanPresetRenderer::selectPhysicalDevice() {
    uint32_t gpuCount = 0;
    vkEnumeratePhysicalDevices(*instance_, &gpuCount, nullptr);
    if (gpuCount == 0) {
        LOGE("selectPhysicalDevice: no GPUs found");
        throw std::runtime_error("No Vulkan physical devices");
    }

    std::vector<VkPhysicalDevice> devices(gpuCount);
    vkEnumeratePhysicalDevices(*instance_, &gpuCount, devices.data());

    for (VkPhysicalDevice pd : devices) {
        uint32_t queueCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(pd, &queueCount, nullptr);
        if (queueCount == 0) continue;

        std::vector<VkQueueFamilyProperties> queues(queueCount);
        vkGetPhysicalDeviceQueueFamilyProperties(pd, &queueCount, queues.data());

        for (uint32_t q = 0; q < queueCount; ++q) {
            if ((queues[q].queueFlags & VK_QUEUE_GRAPHICS_BIT) &&
                (queues[q].queueFlags & VK_QUEUE_PRESENT_BIT)) {
                // Check surface support
                VkBool32 presentSupport = VK_FALSE;
                vkGetPhysicalDeviceSurfaceSupportKHR(pd, q, *surface_, &presentSupport);
                if (presentSupport) {
                    physicalDevice_              = pd;
                    graphicsQueueFamilyIndex_    = q;
                    presentQueueFamilyIndex_     = q;
                    LOGI("Selected GPU %d, queue family %d", static_cast<int>(physicalDevice_), static_cast<int>(q));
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
    queueCI.sType                      = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    queueCI.queueFamilyIndex           = graphicsQueueFamilyIndex_;
    queueCI.queueCount                 = 1;
    queueCI.pQueuePriorities           = &queuePriority;

    VkDeviceCreateInfo deviceCI = {};
    deviceCI.sType              = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    deviceCI.queueCreateInfoCount = 1;
    deviceCI.pQueueCreateInfos  = &queueCI;

    device = new VkDevice;
    if (vkCreateDevice(physicalDevice_, &deviceCI, nullptr, device) != VK_SUCCESS) {
        LOGE("createDevice: vkCreateDevice failed");
        throw std::runtime_error("vkCreateDevice failed");
    }

    vkGetDeviceQueue(*device, graphicsQueueFamilyIndex_, 0, &graphicsQueue_);
    vkGetDeviceQueue(*device, presentQueueFamilyIndex_,  0, &presentQueue_);
}

// ── createSurface() ────────────────────────────────────────────

void VulkanPresetRenderer::createSurface() {
    VkAndroidSurfaceCreateInfoKHR sci = {};
    sci.sType       = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
    sci.window      = window_;

    surface = new VkSurfaceKHR;
    if (vkCreateAndroidSurfaceKHR(*instance, &sci, nullptr, surface) != VK_SUCCESS) {
        LOGE("createSurface: vkCreateAndroidSurfaceKHR failed");
        throw std::runtime_error("vkCreateAndroidSurfaceKHR failed");
    }
}

// ── createSwapchain() ──────────────────────────────────────────

void VulkanPresetRenderer::createSwapchain() {
    VkSurfaceCapabilitiesKHR caps;
    vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physicalDevice_, *surface_, &caps);

    uint32_t formatCount = 0;
    vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice_, *surface_, &formatCount, nullptr);
    std::vector<VkSurfaceFormatKHR> formats(formatCount);
    vkGetPhysicalDeviceSurfaceFormatsKHR(physicalDevice_, *surface_, &formatCount, formats.data());

    // Pick format: prefer XR8888, fall back to first available
    VkSurfaceFormatKHR surfaceFormat = formats[0];
    for (const auto& f : formats) {
        if (f.format == VK_FORMAT_B8G8R8A8_UNORM) {
            surfaceFormat = f;
            break;
        }
    }
    swapchainFormat_ = surfaceFormat.format;

    // Present mode: MAILBOX (triple-buffer, no tearing) if available
    uint32_t presentModeCount = 0;
    vkGetPhysicalDeviceSurfacePresentModesKHR(physicalDevice_, *surface_, &presentModeCount, nullptr);
    std::vector<VkPresentModeKHR> presentModes(presentModeCount);
    vkGetPhysicalDeviceSurfacePresentModesKHR(physicalDevice_, *surface_, &presentModeCount, presentModes.data());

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
        extent.width  = std::max(caps.minImageExtent.width,  std::min(caps.maxImageExtent.width,  width_));
        extent.height = std::max(caps.minImageExtent.height, std::min(caps.maxImageExtent.height, height_));
    }

    VkSwapchainCreateInfoKHR sci = {};
    sci.sType            = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR;
    sci.surface          = *surface_;
    sci.minImageCount    = desiredImages;
    sci.imageFormat      = swapchainFormat_;
    sci.imageColorSpace  = surfaceFormat.colorSpace;
    sci.imageExtent      = extent;
    sci.imageArrayLayers = 1;
    sci.imageUsage       = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;

    if (graphicsQueueFamilyIndex_ != presentQueueFamilyIndex_) {
        sci.imageSharingMode = VK_SHARING_MODE_CONCURRENT;
        uint32_t indices[] = { graphicsQueueFamilyIndex_, presentQueueFamilyIndex_ };
        sci.queueFamilyIndexCount = 2;
        sci.pQueueFamilyIndices   = indices;
    } else {
        sci.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    }

    sci.preTransform       = caps.currentTransform;
    sci.compositeAlpha     = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
    sci.presentMode        = presentMode;
    sci.clipped            = VK_TRUE;

    if (swapchain_) vkDestroySwapchainKHR(*device_, *swapchain_, nullptr);
    swapchain_ = new VkSwapchainKHR;
    if (vkCreateSwapchainKHR(*device_, &sci, nullptr, swapchain_) != VK_SUCCESS) {
        LOGE("createSwapchain: vkCreateSwapchainKHR failed");
        throw std::runtime_error("vkCreateSwapchainKHR failed");
    }

    vkGetSwapchainImagesKHR(*device_, *swapchain_, &imageCount_, nullptr);
    LOGI("Swapchain created: %dx%d, %d images", static_cast<int>(extent.width), static_cast<int>(extent.height), static_cast<int>(imageCount_));
}

// ── createImageViews() ─────────────────────────────────────────

void VulkanPresetRenderer::createImageViews() {
    std::vector<VkImage> images(imageCount_);
    vkGetSwapchainImagesKHR(*device_, *swapchain_, &imageCount_, images.data());

    imageViews_ = new VkImageView[imageCount_];
    for (uint32_t i = 0; i < imageCount_; ++i) {
        VkImageViewCreateInfo ci = {};
        ci.sType    = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        ci.image    = images[i];
        ci.viewType = VK_IMAGE_VIEW_TYPE_2D;
        ci.format   = swapchainFormat_;
        ci.subresourceRange.aspectMask     = VK_IMAGE_ASPECT_COLOR_BIT;
        ci.subresourceRange.baseMipLevel   = 0;
        ci.subresourceRange.levelCount     = 1;
        ci.subresourceRange.baseArrayLayer = 0;
        ci.subresourceRange.layerCount     = 1;

        if (vkCreateImageView(*device_, &ci, nullptr, &imageViews_[i]) != VK_SUCCESS)
            throw std::runtime_error("vkCreateImageView failed");
    }
}

// ── createRenderPass() ─────────────────────────────────────────

void VulkanPresetRenderer::createRenderPass() {
    VkAttachmentDescription colorAttachment = {};
    colorAttachment.format    = swapchainFormat_;
    colorAttachment.samples   = VK_SAMPLE_COUNT_1_BIT;
    colorAttachment.loadOp    = VK_ATTACHMENT_LOAD_OP_CLEAR;
    colorAttachment.storeOp   = VK_ATTACHMENT_STORE_OP_STORE;
    colorAttachment.stencilLoadOp  = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    colorAttachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    colorAttachment.initialLayout   = VK_IMAGE_LAYOUT_UNDEFINED;
    colorAttachment.finalLayout     = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;

    VkAttachmentReference colorRef = {};
    colorRef.attachment = 0;
    colorRef.layout     = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;

    VkSubpassDescription subpass = {};
    subpass.pipelineBindPoint       = VK_PIPELINE_BIND_POINT_GRAPHICS;
    subpass.colorAttachmentCount    = 1;
    subpass.pColorAttachments       = &colorRef;

    VkRenderPassCreateInfo rpci = {};
    rpci.sType       = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
    rpci.attachmentCount = 1;
    rpci.pAttachments    = &colorAttachment;
    rpci.subpassCount    = 1;
    rpci.pSubpasses      = &subpass;

    renderPass_ = new VkRenderPass;
    if (vkCreateRenderPass(*device_, &rpci, nullptr, renderPass_) != VK_SUCCESS)
        throw std::runtime_error("vkCreateRenderPass failed");

    // Also create framebuffers (may be recreated on resize)
    delete[] framebuffers_;
    framebuffers_ = new VkFramebuffer[imageCount_];
    std::vector<VkImage> images(imageCount_);
    vkGetSwapchainImagesKHR(*device_, *swapchain_, &imageCount_, images.data());

    for (uint32_t i = 0; i < imageCount_; ++i) {
        VkFramebufferCreateInfo fci = {};
        fci.sType           = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
        fci.renderPass      = *renderPass_;
        fci.attachmentCount = 1;
        fci.pAttachments    = &imageViews_[i];
        fci.width           = width_;
        fci.height          = height_;
        fci.layers          = 1;

        if (vkCreateFramebuffer(*device_, &fci, nullptr, &framebuffers_[i]) != VK_SUCCESS)
            throw std::runtime_error("vkCreateFramebuffer failed");
    }
}

// ── createDescriptorSetLayout() ────────────────────────────────
// Binding 0: Spectrum SSBO (all presets)
// Binding 1: Time UBO (liquid_ferrofluid only, but declared for all pipelines)

void VulkanPresetRenderer::createDescriptorSetLayout() {
    VkDescriptorSetLayoutBinding bindings[2];
    memset(bindings, 0, sizeof(bindings));

    bindings[0].binding            = 0;
    bindings[0].descriptorType     = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    bindings[0].descriptorCount    = 1;
    bindings[0].stageFlags         = VK_SHADER_STAGE_FRAGMENT_BIT;

    bindings[1].binding            = 1;
    bindings[1].descriptorType     = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    bindings[1].descriptorCount    = 1;
    bindings[1].stageFlags         = VK_SHADER_STAGE_FRAGMENT_BIT;

    VkDescriptorSetLayoutCreateInfo ci = {};
    ci.sType         = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
    ci.bindingCount  = 2;
    ci.pBindings     = bindings;

    descriptorSetLayout_ = new VkDescriptorSetLayout;
    if (vkCreateDescriptorSetLayout(*device_, &ci, nullptr, descriptorSetLayout_) != VK_SUCCESS)
        throw std::runtime_error("vkCreateDescriptorSetLayout failed");
}

// ── loadShaderModule() ─────────────────────────────────────────

VkShaderModule VulkanPresetRenderer::loadShaderModule(const char* assetName) {
    AAsset* asset = AAssetManager_open(assetManager_, assetName, AASSET_MODE_BUFFER);
    if (!asset) {
        LOGE("loadShaderModule: cannot open asset %s", assetName);
        throw std::runtime_error(std::string("Cannot open shader asset: ") + assetName);
    }
    const void* data   = AAsset_getBuffer(asset);
    size_t      length = AAsset_getLength(asset);
    if (!data || length == 0) { AAsset_close(asset); throw std::runtime_error(std::string("Empty shader asset: ") + assetName); }

    VkShaderModuleCreateInfo ci = {};
    ci.sType    = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
    ci.codeSize = static_cast<uint32_t>(length);
    ci.pCode    = static_cast<const uint32_t*>(data);
    VkShaderModule module;
    VkResult res = vkCreateShaderModule(*device_, &ci, nullptr, &module);
    AAsset_close(asset);
    if (res != VK_SUCCESS) {
        LOGE("loadShaderModule: vkCreateShaderModule failed for %s", assetName);
        throw std::runtime_error(std::string("vkCreateShaderModule failed: ") + assetName);
    }
    LOGI("Loaded shader: %s (%zu bytes)", assetName, length);
    return module;
}

// ── createGraphicsPipeline() ───────────────────────────────────

void VulkanPresetRenderer::createGraphicsPipeline() {
    // Load vertex + fragment SPIR-V
    VkShaderModule vertModule = loadShaderModule(PRESET_VERT[presetIndex_]);
    VkShaderModule fragModule = loadShaderModule(PRESET_FRAG[presetIndex_]);

    VkPipelineShaderStageCreateInfo vertStage = {};
    vertStage.sType        = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    vertStage.stage        = VK_SHADER_STAGE_VERTEX_BIT;
    vertStage.module       = vertModule;
    vertStage.pName        = "main";

    VkPipelineShaderStageCreateInfo fragStage = {};
    fragStage.sType        = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    fragStage.stage        = VK_SHADER_STAGE_FRAGMENT_BIT;
    fragStage.module       = fragModule;
    fragStage.pName        = "main";

    VkPipelineShaderStageCreateInfo stages[] = { vertStage, fragStage };

    // Fullscreen triangle: no vertex input
    VkPipelineVertexInputStateCreateInfo vertexInput = {};
    vertexInput.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
    vertexInput.vertexBindingDescriptionCount = 0;
    vertexInput.vertexAttributeDescriptionCount = 0;

    // Fullscreen triangle via provoking-vertex mode (triangle list)
    VkPipelineInputAssemblyStateCreateInfo inputAssembly = {};
    inputAssembly.sType                = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
    inputAssembly.topology             = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;

    // Viewport + scissor (set to cover entire framebuffer)
    VkViewport viewport = {};
    viewport.x          = 0;
    viewport.y          = 0;
    viewport.width      = static_cast<float>(width_);
    viewport.height     = static_cast<float>(height_);
    viewport.minDepth   = 0.0f;
    viewport.maxDepth   = 1.0f;

    VkRect2D scissor = {};
    scissor.extent.width  = width_;
    scissor.extent.height = height_;

    VkPipelineViewportStateCreateInfo viewportState = {};
    viewportState.sType         = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
    viewportState.viewportCount = 1;
    viewportState.pViewports    = &viewport;
    viewportState.scissorCount  = 1;
    viewportState.pScissors     = &scissor;

    // No rasterization (fullscreen quad, fragment-only)
    VkPipelineRasterizationStateCreateInfo raster = {};
    raster.sType        = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
    raster.polygonMode  = VK_POLYGON_MODE_FILL;
    raster.lineWidth    = 1.0f;

    VkPipelineMultisampleStateCreateInfo multisample = {};
    multisample.sType            = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
    multisample.sampleShadingEnable = VK_FALSE;
    multisample.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;

    VkPipelineColorBlendAttachmentState blend = {};
    blend.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                           VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;
    blend.blendEnable = VK_FALSE;

    VkPipelineColorBlendStateCreateInfo blendState = {};
    blendState.sType        = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
    blendState.attachmentCount = 1;
    blendState.pAttachments    = &blend;

    // Push constants: 16 bytes (vec4) in fragment stage
    VkPushConstantRange pushRange = {};
    pushRange.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
    pushRange.offset     = 0;
    pushRange.size       = 16;

    VkPipelineLayoutCreateInfo ppci = {};
    ppci.sType                  = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    ppci.setLayoutCount         = 1;
    ppci.pSetLayouts            = descriptorSetLayout_;
    ppci.pushConstantRangeCount = 1;
    ppci.pPushConstantRanges    = &pushRange;

    pipelineLayout_ = new VkPipelineLayout;
    if (vkCreatePipelineLayout(*device_, &ppci, nullptr, pipelineLayout_) != VK_SUCCESS)
        throw std::runtime_error("vkCreatePipelineLayout failed");

    VkGraphicsPipelineCreateInfo pci = {};
    pci.sType                = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
    pci.stageCount           = 2;
    pci.pStages              = stages;
    pci.pVertexInputState    = &vertexInput;
    pci.pInputAssemblyState  = &inputAssembly;
    pci.pViewportState       = &viewportState;
    pci.pRasterizationState  = &raster;
    pci.pMultisampleState    = &multisample;
    pci.pColorBlendState     = &blendState;
    pci.layout               = *pipelineLayout_;
    pci.renderPass           = *renderPass_;
    pci.subpass              = 0;

    graphicsPipeline_ = new VkPipeline;
    VkPipeline nullPipe;
    if (vkCreateGraphicsPipelines(*device_, VK_NULL_HANDLE, 1, &pci, nullptr, graphicsPipeline_) != VK_SUCCESS)
        throw std::runtime_error("vkCreateGraphicsPipelines failed");

    vkDestroyShaderModule(*device_, vertModule, nullptr);
    vkDestroyShaderModule(*device_, fragModule, nullptr);

    LOGI("Graphics pipeline created for preset %d", presetIndex_);
}

// ── createDescriptorPool() / allocateDescriptorSet() ───────────

void VulkanPresetRenderer::createDescriptorPool() {
    VkDescriptorPoolSize poolSizes[] = {
        { VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1 },
        { VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,  1 },
    };
    VkDescriptorPoolCreateInfo ci = {};
    ci.sType         = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    ci.poolSizeCount = 2;
    ci.pPoolSizes    = poolSizes;
    ci.maxSets       = 1;
    descriptorPool_ = new VkDescriptorPool;
    if (vkCreateDescriptorPool(*device_, &ci, nullptr, descriptorPool_) != VK_SUCCESS)
        throw std::runtime_error("vkCreateDescriptorPool failed");
}

void VulkanPresetRenderer::allocateDescriptorSet() {
    VkDescriptorSetAllocateInfo aii = {};
    aii.sType            = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    aii.descriptorPool   = *descriptorPool_;
    aii.descriptorSetCount = 1;
    descriptorSet_       = new VkDescriptorSet;
    aii.pSetLayouts      = descriptorSetLayout_;
    if (vkAllocateDescriptorSets(*device_, &aii, descriptorSet_) != VK_SUCCESS)
        throw std::runtime_error("vkAllocateDescriptorSets failed");
}

// ── createSpectrumBuffer() ─────────────────────────────────────

void VulkanPresetRenderer::createSpectrumBuffer() {
    VkDeviceSize bufSize = SPECTRUM_BUFFER_BYTES;

    // Staging buffer (host visible, transient)
    VkBufferCreateInfo sci = {};
    sci.sType          = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    sci.size           = bufSize;
    sci.usage          = VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
    sci.sharingMode    = VK_SHARING_MODE_EXCLUSIVE;

    VkMemoryAllocateInfo memAlloc = {};
    memAlloc.sType       = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    memAlloc.allocationSize = bufSize;
    memAlloc.memoryTypeIndex = 0; // filled below

    spectrumStagingBuffer_ = new VkBuffer;
    spectrumStagingMemory_ = new VkDeviceMemory;

    vkCreateBuffer(*device_, &sci, nullptr, spectrumStagingBuffer_);

    VkMemoryRequirements req;
    vkGetBufferMemoryRequirements(*device_, *spectrumStagingBuffer_, &req);
    memAlloc.allocationSize = req.size;

    VkPhysicalDeviceMemoryProperties memProps;
    vkGetPhysicalDeviceMemoryProperties(physicalDevice_, &memProps);
    for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
        if ((req.memoryTypeBits & (1 << i)) &&
            (memProps.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) &&
            (memProps.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) {
            memAlloc.memoryTypeIndex = i;
            break;
        }
    }
    vkAllocateMemory(*device_, &memAlloc, nullptr, spectrumStagingMemory_);
    vkBindBufferMemory(*device_, *spectrumStagingBuffer_, *spectrumStagingMemory_, 0);

    // Device-local storage buffer
    sci.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
    spectrumBuffer_ = new VkBuffer;
    spectrumBufferMemory_ = new VkDeviceMemory;
    vkCreateBuffer(*device_, &sci, nullptr, spectrumBuffer_);
    vkGetBufferMemoryRequirements(*device_, *spectrumBuffer_, &req);
    memAlloc.allocationSize = req.size;
    for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
        if ((req.memoryTypeBits & (1 << i)) &&
            !(memProps.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)) {
            memAlloc.memoryTypeIndex = i;
            break;
        }
    }
    vkAllocateMemory(*device_, &memAlloc, nullptr, spectrumBufferMemory_);
    vkBindBufferMemory(*device_, *spectrumBuffer_, *spectrumBufferMemory_, 0);
}

// ── createTimeUniformBuffer() ──────────────────────────────────

void VulkanPresetRenderer::createTimeUniformBuffer() {
    VkDeviceSize bufSize = 256; // UBO minimal alignment
    VkBufferCreateInfo bi = {};
    bi.sType     = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bi.size      = bufSize;
    bi.usage     = VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
    bi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

    timeUniformBuffer_ = new VkBuffer;
    timeUniformMemory_ = new VkDeviceMemory;
    vkCreateBuffer(*device_, &bi, nullptr, timeUniformBuffer_);

    VkMemoryRequirements req;
    vkGetBufferMemoryRequirements(*device_, *timeUniformBuffer_, &req);

    VkMemoryAllocateInfo mi = {};
    mi.sType       = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mi.allocationSize = req.size;

    VkPhysicalDeviceMemoryProperties memProps;
    vkGetPhysicalDeviceMemoryProperties(physicalDevice_, &memProps);
    for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
        if ((req.memoryTypeBits & (1 << i)) &&
            (memProps.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) &&
            (memProps.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) {
            mi.memoryTypeIndex = i;
            break;
        }
    }
    vkAllocateMemory(*device_, &mi, nullptr, timeUniformMemory_);
    vkBindBufferMemory(*device_, *timeUniformBuffer_, *timeUniformMemory_, 0);
    vkMapMemory(*device_, *timeUniformMemory_, 0, bufSize, 0, (void**)&timeUniformMapped_);
}

// ── createCommandPool() ────────────────────────────────────────

void VulkanPresetRenderer::createCommandPool() {
    VkCommandPoolCreateInfo ci = {};
    ci.sType            = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    ci.queueFamilyIndex = graphicsQueueFamilyIndex_;
    ci.flags            = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    commandPool_ = new VkCommandPool;
    if (vkCreateCommandPool(*device_, &ci, nullptr, commandPool_) != VK_SUCCESS)
        throw std::runtime_error("vkCreateCommandPool failed");
}

// ── createCommandBuffers() ─────────────────────────────────────

void VulkanPresetRenderer::createCommandBuffers() {
    commandBuffers_ = new VkCommandBuffer[imageCount_];
    VkCommandBufferAllocateInfo ai = {};
    ai.sType       = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    ai.commandPool = *commandPool_;
    ai.level       = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    ai.commandBufferCount = imageCount_;
    if (vkAllocateCommandBuffers(*device_, &ai, commandBuffers_) != VK_SUCCESS)
        throw std::runtime_error("vkAllocateCommandBuffers failed");
}

// ── createSyncPrimitives() ─────────────────────────────────────

void VulkanPresetRenderer::createSyncPrimitives() {
    imageAvailableSemaphores_ = new VkSemaphore[imageCount_];
    renderFinishedSemaphores_ = new VkSemaphore[imageCount_];
    inFlightFences_           = new VkFence[imageCount_];

    VkSemaphoreCreateInfo semCI = {};
    semCI.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;

    VkFenceCreateInfo fenceCI = {};
    fenceCI.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    fenceCI.flags = VK_FENCE_CREATE_SIGNALED_BIT;

    for (uint32_t i = 0; i < imageCount_; ++i) {
        if (vkCreateSemaphore(*device_, &semCI, nullptr, &imageAvailableSemaphores_[i]) != VK_SUCCESS ||
            vkCreateSemaphore(*device_, &semCI, nullptr, &renderFinishedSemaphores_[i]) != VK_SUCCESS ||
            vkCreateFence(*device_, &fenceCI, nullptr, &inFlightFences_[i]) != VK_SUCCESS)
            throw std::runtime_error("Failed to create sync primitives");
    }

    // Transient fence for uniform uploads
    VkFenceCreateInfo tfCI = {};
    tfCI.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    tfCI.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    transientFence_ = VK_NULL_HANDLE;
    vkCreateFence(*device_, &tfCI, nullptr, &transientFence_);
}

// ── transitionImageLayout() ────────────────────────────────────

void VulkanPresetRenderer::transitionImageLayout(VkImage image, VkImageLayout oldLayout,
                                                  VkImageLayout newLayout, VkCommandBuffer cmd) {
    VkImageMemoryBarrier barrier = {};
    barrier.sType              = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    barrier.oldLayout          = oldLayout;
    barrier.newLayout          = newLayout;
    barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.image              = image;
    barrier.subresourceRange.aspectMask     = VK_IMAGE_ASPECT_COLOR_BIT;
    barrier.subresourceRange.levelCount     = 1;
    barrier.subresourceRange.layerCount     = 1;

    VkPipelineStageFlags srcStage, dstStage;
    if (oldLayout == VK_IMAGE_LAYOUT_UNDEFINED && newLayout == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) {
        barrier.srcAccessMask = 0;
        barrier.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        srcStage = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
        dstStage = VK_PIPELINE_STAGE_TRANSFER_BIT;
    } else if (oldLayout == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL &&
               newLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        barrier.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        srcStage = VK_PIPELINE_STAGE_TRANSFER_BIT;
        dstStage = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
    } else if (oldLayout == VK_IMAGE_LAYOUT_UNDEFINED &&
               newLayout == VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL) {
        barrier.srcAccessMask = 0;
        barrier.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
        srcStage = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
        dstStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    } else {
        barrier.srcAccessMask = 0;
        barrier.dstAccessMask = 0;
        srcStage = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
        dstStage = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
    }

    vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, 0, nullptr, 0, nullptr, 1, &barrier);
}

// ── recordCommandBuffer() ──────────────────────────────────────

void VulkanPresetRenderer::recordCommandBuffer(VkCommandBuffer cmd, uint32_t imageIndex) {
    VkCommandBufferBeginInfo beginInfo = {};
    beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    vkBeginCommandBuffer(cmd, &beginInfo);

    // Start render pass
    VkClearValue clearColor = { { {0.0f, 0.0f, 0.0f, 1.0f} } };
    VkRenderPassBeginInfo rpBegin = {};
    rpBegin.sType       = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
    rpBegin.renderPass  = *renderPass_;
    rpBegin.framebuffer = framebuffers_[imageIndex];
    rpBegin.renderArea.extent.width  = width_;
    rpBegin.renderArea.extent.height = height_;
    rpBegin.clearValueCount = 1;
    rpBegin.pClearValues    = &clearColor;
    vkCmdBeginRenderPass(cmd, &rpBegin, VK_SUBPASS_CONTENTS_INLINE);

    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, *graphicsPipeline_);
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, *pipelineLayout_,
                            0, 1, descriptorSet_, 0, nullptr);

    // Push constants: [beat, gain, intensity, elapsed]
    float pushData[4] = {
        smoothedBeat_,
        smoothedGain_,
        smoothedIntensity_,
        static_cast<float>(elapsedTime_),
    };
    vkCmdPushConstants(cmd, *pipelineLayout_, VK_SHADER_STAGE_FRAGMENT_BIT, 0, 16, pushData);

    // Draw fullscreen triangle (3 vertices, generated in vertex shader)
    vkCmdDraw(cmd, 3, 1, 0, 0);

    vkCmdEndRenderPass(cmd);
    vkEndCommandBuffer(cmd);
}

// ── updateDescriptorSet() ──────────────────────────────────────

void VulkanPresetRenderer::updateDescriptorSet() {
    VkWriteDescriptorSet writes[2];
    memset(writes, 0, sizeof(writes));

    // Binding 0: Spectrum SSBO
    VkDescriptorBufferInfo spectrumInfo = {};
    spectrumInfo.buffer = *spectrumBuffer_;
    spectrumInfo.offset = 0;
    spectrumInfo.range  = SPECTRUM_BUFFER_BYTES;

    writes[0].sType           = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[0].dstSet          = *descriptorSet_;
    writes[0].dstBinding      = 0;
    writes[0].descriptorCount = 1;
    writes[0].descriptorType  = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writes[0].pBufferInfo     = &spectrumInfo;

    // Binding 1: Time UBO
    VkDescriptorBufferInfo timeInfo = {};
    timeInfo.buffer = *timeUniformBuffer_;
    timeInfo.offset = 0;
    timeInfo.range  = 256;

    writes[1].sType           = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[1].dstSet          = *descriptorSet_;
    writes[1].dstBinding      = 1;
    writes[1].descriptorCount = 1;
    writes[1].descriptorType  = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    writes[1].pBufferInfo     = &timeInfo;

    vkUpdateDescriptorSets(*device_, 2, writes, 0, nullptr);
}

// ── uploadSpectrum() ───────────────────────────────────────────
// Upload spectrum data via staging buffer → device-local buffer.

void VulkanPresetRenderer::uploadSpectrum(const float* data, size_t count) {
    size_t byteCount = count * sizeof(float);
    if (byteCount > SPECTRUM_BUFFER_BYTES)
        byteCount = SPECTRUM_BUFFER_BYTES;
    if (byteCount == 0) return;

    void* dst;
    vkMapMemory(*device_, *spectrumStagingMemory_, 0, byteCount, 0, &dst);
    memcpy(dst, data, byteCount);
    vkUnmapMemory(*device_, *spectrumStagingMemory_);

    // Record transient command buffer for transfer
    VkCommandBufferAllocateInfo ai = {};
    ai.sType       = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    ai.commandPool = *commandPool_;
    ai.level       = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    ai.commandBufferCount = 1;
    VkCommandBuffer cmd;
    vkAllocateCommandBuffers(*device_, &ai, &cmd);

    VkCommandBufferBeginInfo bi = {};
    bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    vkBeginCommandBuffer(cmd, &bi);

    VkBufferCopy copyRegion = {};
    copyRegion.size = byteCount;
    vkCmdCopyBuffer(cmd, *spectrumStagingBuffer_, *spectrumBuffer_, 1, &copyRegion);

    vkEndCommandBuffer(cmd);

    // Wait for transient fence, submit, signal
    vkWaitForFences(*device_, 1, &transientFence_, VK_TRUE, UINT64_MAX);
    vkResetFences(*device_, 1, &transientFence_);

    VkSubmitInfo si = {};
    si.sType           = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.commandBufferCount = 1;
    si.pCommandBuffers   = &cmd;
    vkQueueSubmit(graphicsQueue_, 1, &si, transientFence_);

    vkFreeCommandBuffers(*device_, *commandPool_, 1, &cmd);
}

// ── uploadTimeUniform() ────────────────────────────────────────

void VulkanPresetRenderer::uploadTimeUniform(float time) {
    if (!timeUniformMapped_) return;
    // timeUniformMapped is a host-visible, coherent UBO
    timeUniformMapped_[0] = time;
}

// ── recreateSwapchain() ────────────────────────────────────────

VkResult VulkanPresetRenderer::recreateSwapchain() {
    vkDeviceWaitIdle(*device_);

    for (uint32_t i = 0; i < imageCount_; ++i) {
        if (commandBuffers_)   vkFreeCommandBuffers(*device_, *commandPool_, 1, &commandBuffers_[i]);
        if (imageViews_)       vkDestroyImageView(*device_, imageViews_[i], nullptr);
        if (framebuffers_)     vkDestroyFramebuffer(*device_, framebuffers_[i], nullptr);
    }
    if (swapchain_) {
        vkDestroySwapchainKHR(*device_, *swapchain_, nullptr);
        swapchain_ = nullptr;
    }

    delete[] commandBuffers_;   commandBuffers_   = nullptr;
    delete[] imageViews_;       imageViews_       = nullptr;
    delete[] framebuffers_;     framebuffers_     = nullptr;

    createSwapchain();
    createImageViews();
    createRenderPass();
    createCommandBuffers();
    updateDescriptorSet();

    return VK_SUCCESS;
}

// ── presetNameToAsset() ────────────────────────────────────────

const char* VulkanPresetRenderer::presetNameToAsset(uint32_t index, bool isFragment) {
    return isFragment ? PRESET_FRAG[index] : PRESET_VERT[index];
}

// ── initialize() ───────────────────────────────────────────────

bool VulkanPresetRenderer::initialize(ANativeWindow* window, AAssetManager* assets,
                                       const char* presetId) {
    LOGI("VulkanPresetRenderer::initialize(%s)", presetId);

    window_      = window;
    assetManager_ = assets;
    ANativeWindow_acquire(window);

    // Determine preset index from id
    presetIndex_ = 0;
    if (presetId) {
        if (strstr(presetId, "ferrofluid"))    presetIndex_ = 1;
        else if (strstr(presetId, "synthwave")) presetIndex_ = 2;
        else if (strstr(presetId, "particle"))  presetIndex_ = 3;
    }
    LOGI("Preset index: %d", presetIndex_);

    // Get initial dimensions
    width_  = ANativeWindow_getWidth(window);
    height_ = ANativeWindow_getHeight(window);
    if (width_ == 0 || height_ == 0) {
        width_  = 1080;
        height_ = 1920;
        LOGW("Window has 0 dimensions, using fallback %dx%d", width_, height_);
    }

    try {
        // 1. Create Vulkan instance
        VkApplicationInfo appInfo = {};
        appInfo.sType    = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        appInfo.pApplicationName    = "Lumen Viz";
        appInfo.applicationVersion  = VK_MAKE_VERSION(1, 0, 0);
        appInfo.pEngineName         = "Lumen Native";
        appInfo.engineVersion       = VK_MAKE_VERSION(1, 0, 0);
        appInfo.apiVersion          = VK_API_VERSION_1_0;

        VkInstanceCreateInfo ici = {};
        ici.sType              = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        ici.pApplicationInfo   = &appInfo;

        // Enable Android surface extension
        ici.enabledExtensionCount     = 1;
        const char* extensions[] = { VK_KHR_ANDROID_SURFACE_EXTENSION_NAME };
        ici.ppEnabledExtensionNames   = extensions;

        instance_ = new VkInstance;
        if (vkCreateInstance(&ici, nullptr, instance_) != VK_SUCCESS) {
            LOGE("initialize: vkCreateInstance failed");
            return false;
        }

        // 2. Create surface
        createSurface();

        // 3. Select GPU
        selectPhysicalDevice();

        // 4. Create logical device
        createDevice();

        // 5. Create swapchain
        createSwapchain();
        createImageViews();
        createRenderPass();

        // 6. Create descriptor set layout
        createDescriptorSetLayout();

        // 7. Create graphics pipeline
        createGraphicsPipeline();

        // 8. Create descriptor pool + allocate set
        createDescriptorPool();
        allocateDescriptorSet();

        // 9. Create spectrum buffer (SSBO) + time uniform buffer (UBO)
        createSpectrumBuffer();
        createTimeUniformBuffer();

        // 10. Create command pool + buffers
        createCommandPool();
        createCommandBuffers();

        // 11. Create sync primitives
        createSyncPrimitives();

        // 12. Update descriptor set
        updateDescriptorSet();

        // 13. Upload initial zeroed spectrum
        static float initialSpectrum[MAX_SPECTRUM_SIZE] = {};
        uploadSpectrum(initialSpectrum, MAX_SPECTRUM_SIZE);
        vkDeviceWaitIdle(*device_);

        initialized_ = true;
        LOGI("VulkanPresetRenderer initialized successfully");
        return true;

    } catch (const std::exception& e) {
        LOGE("initialize: %s", e.what());
        cleanup();
        return false;
    }
}

// ── resize() ───────────────────────────────────────────────────

void VulkanPresetRenderer::resize(uint32_t width, uint32_t height) {
    if (!initialized_) return;
    if (width == 0 || height == 0) return; // skip spurious resize

    width_  = width;
    height_ = height;
    LOGI("resize: %dx%d", width_, height_);
    recreateSwapchain();
}

// ── render() ───────────────────────────────────────────────────

void VulkanPresetRenderer::render(const float* monoPcm, size_t pcmCount,
                                   const float* bands, size_t bandCount,
                                   const float* spectrum, size_t spectrumCount,
                                   float intensity, int32_t sampleRateHz, int64_t frameTimeNanos) {
    if (!initialized_) {
        LOGW("render: not initialized");
        return;
    }

    // Elapsed time tracking
    if (lastFrameTimeNanos_ == 0) lastFrameTimeNanos_ = frameTimeNanos;
    double dt = static_cast<double>(frameTimeNanos - lastFrameTimeNanos_) / 1e9;
    elapsedTime_ += dt;
    lastFrameTimeNanos_ = frameTimeNanos;

    // ── Audio processing via DSP processor ────────────────────
    AudioDspProcessor dsp;
    dsp.processFrame(monoPcm, pcmCount, sampleRateHz);

    static float workSpectrum[MAX_SPECTRUM_SIZE] = {};
    static float workBands[MAX_BANDS_SIZE] = {};
    if (spectrum && spectrumCount > 0) {
        size_t copyLen = std::min(spectrumCount, MAX_SPECTRUM_SIZE);
        memcpy(workSpectrum, spectrum, copyLen * sizeof(float));
    } else if (monoPcm && pcmCount > 0) {
        // Fallback: build spectrum from mono PCM using DSP's internal FFT
        float* dspSpec = dsp.getOutputSpectrum();
        size_t dspLen  = dsp.getOutputSpectrumSize();
        size_t copyLen = std::min(dspLen, MAX_SPECTRUM_SIZE);
        if (dspSpec && copyLen > 0)
            memcpy(workSpectrum, dspSpec, copyLen * sizeof(float));
    }

    if (bands && bandCount > 0) {
        size_t copyLen = std::min(bandCount, MAX_BANDS_SIZE);
        memcpy(workBands, bands, copyLen * sizeof(float));
    }

    // Smooth reactive parameters
    float beatFrac   = dsp.getBeatFrac();
    float gain       = dsp.getGain();
    smoothedBeat_     = smoothedBeat_     * 0.7f + beatFrac   * 0.3f;
    smoothedGain_     = smoothedGain_     * 0.8f + gain       * 0.2f;
    smoothedIntensity_ = smoothedIntensity_ * 0.75f + intensity * 0.25f;

    // Clamp push constants
    smoothedBeat_     = std::max(0.0f, std::min(1.0f, smoothedBeat_));
    smoothedGain_     = std::max(0.0f, std::min(4.0f, smoothedGain_));
    smoothedIntensity_ = std::max(0.0f, std::min(1.0f, smoothedIntensity_));

    // Upload spectrum to GPU
    uploadSpectrum(workSpectrum, MAX_SPECTRUM_SIZE);

    // Upload time uniform
    uploadTimeUniform(static_cast<float>(elapsedTime_));

    // ── Vulkan render frame ───────────────────────────────────
    vkDeviceWaitIdle(*device_); // simple single-threaded path; could be fence-based

    // Record command buffers
    for (uint32_t i = 0; i < imageCount_; ++i) {
        VkCommandBufferBeginInfo beginInfo = {};
        beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        vkBeginCommandBuffer(commandBuffers_[i], &beginInfo);

        VkClearValue clearColor = { { {0.0f, 0.0f, 0.0f, 1.0f} } };
        VkRenderPassBeginInfo rpBegin = {};
        rpBegin.sType       = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
        rpBegin.renderPass  = *renderPass_;
        rpBegin.framebuffer = framebuffers_[i];
        rpBegin.renderArea.extent.width  = width_;
        rpBegin.renderArea.extent.height = height_;
        rpBegin.clearValueCount = 1;
        rpBegin.pClearValues    = &clearColor;
        vkCmdBeginRenderPass(&commandBuffers_[i], &rpBegin, VK_SUBPASS_CONTENTS_INLINE);

        vkCmdBindPipeline(&commandBuffers_[i], VK_PIPELINE_BIND_POINT_GRAPHICS, *graphicsPipeline_);
        vkCmdBindDescriptorSets(&commandBuffers_[i], VK_PIPELINE_BIND_POINT_GRAPHICS, *pipelineLayout_,
                                0, 1, descriptorSet_, 0, nullptr);

        float pushData[4] = {
            smoothedBeat_, smoothedGain_, smoothedIntensity_,
            static_cast<float>(elapsedTime_),
        };
        vkCmdPushConstants(&commandBuffers_[i], *pipelineLayout_, VK_SHADER_STAGE_FRAGMENT_BIT, 0, 16, pushData);

        vkCmdDraw(&commandBuffers_[i], 3, 1, 0, 0);
        vkCmdEndRenderPass(&commandBuffers_[i]);
        vkEndCommandBuffer(&commandBuffers_[i]);
    }

    // Submit to queue
    uint32_t imageIndex;
    if (vkAcquireNextImageKHR(*device_, *swapchain_, UINT64_MAX,
                               imageAvailableSemaphores_[currentFrame_],
                               VK_NULL_HANDLE, &imageIndex) != VK_SUCCESS) {
        LOGW("render: vkAcquireNextImageKHR failed");
        return;
    }

    VkSubmitInfo si = {};
    si.sType              = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.waitSemaphoreCount = 1;
    si.pWaitSemaphores    = &imageAvailableSemaphores_[currentFrame_];
    VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    si.pWaitDstStageMask  = &waitStage;
    si.commandBufferCount = 1;
    si.pCommandBuffers    = &commandBuffers_[imageIndex];
    si.signalSemaphoreCount = 1;
    si.pSignalSemaphores  = &renderFinishedSemaphores_[currentFrame_];

    vkQueueWaitIdle(graphicsQueue_);
    vkResetFences(*device_, 1, &inFlightFences_[currentFrame_]);
    vkQueueSubmit(graphicsQueue_, 1, &si, inFlightFences_[currentFrame_]);

    VkPresentInfoKHR pi = {};
    pi.sType              = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
    pi.waitSemaphoreCount = 1;
    pi.pWaitSemaphores    = &renderFinishedSemaphores_[currentFrame_];
    pi.swapchainCount     = 1;
    pi.pSwapchains        = &swapchain_;
    pi.pImageIndices      = &imageIndex;

    VkResult res = vkQueuePresentKHR(presentQueue_, &pi);
    if (res == VK_ERROR_OUT_OF_DATE_KHR || res == VK_SUBOPTIMAL_KHR) {
        recreateSwapchain();
    }

    currentFrame_ = (currentFrame_ + 1) % imageCount_;
}

// ── release() ──────────────────────────────────────────────────

void VulkanPresetRenderer::release() {
    LOGI("VulkanPresetRenderer::release");
    cleanup();
}

// ── JNI extern "C" entry points ────────────────────────────────

#include <jni.h>

static VulkanPresetRenderer* g_renderer = nullptr;

extern "C" JNIEXPORT jlong JNICALL
Java_com_lumen_viz_ui_VulkanNative_create(JNIEnv* env, jobject thiz,
                                           jobject surface, jobject assetManager,
                                           jstring presetId) {
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    AAssetManager* assets = AAssetManager_fromJava(env, assetManager);
    const char*    id     = presetId ? env->GetStringUTFChars(presetId, nullptr) : nullptr;

    if (!g_renderer) g_renderer = new VulkanPresetRenderer();
    if (!g_renderer->initialize(window, assets, id)) {
        delete g_renderer;
        g_renderer = nullptr;
        if (id) env->ReleaseStringUTFChars(presetId, id);
        return 0;
    }
    if (id) env->ReleaseStringUTFChars(presetId, id);
    return reinterpret_cast<jlong>(g_renderer);
}

extern "C" JNIEXPORT void JNICALL
Java_com_lumen_viz_ui_VulkanNative_resize(JNIEnv* env, jobject thiz, jlong handle,
                                           jint width, jint height) {
    if (!handle) return;
    auto* r = reinterpret_cast<VulkanPresetRenderer*>(handle);
    r->resize(static_cast<uint32_t>(width), static_cast<uint32_t>(height));
}

extern "C" JNIEXPORT void JNICALL
Java_com_lumen_viz_ui_VulkanNative_render(JNIEnv* env, jobject thiz, jlong handle,
                                           jfloatArray monoPcm, jfloatArray bands,
                                           jfloatArray spectrum, jfloat intensity,
                                           jint sampleRateHz, jlong frameTimeNanos) {
    if (!handle) return;
    auto* r = reinterpret_cast<VulkanPresetRenderer*>(handle);

    const float* pcm   = monoPcm   ? env->GetFloatArrayElements(monoPcm,   nullptr) : nullptr;
    const float* b     = bands     ? env->GetFloatArrayElements(bands,     nullptr) : nullptr;
    const float* spec  = spectrum  ? env->GetFloatArrayElements(spectrum,  nullptr) : nullptr;
    size_t pcmCount    = monoPcm   ? env->GetArrayLength(monoPcm)   : 0;
    size_t bCount      = bands     ? env->GetArrayLength(bands)     : 0;
    size_t specCount   = spectrum  ? env->GetArrayLength(spectrum)  : 0;

    r->render(pcm, pcmCount, b, bCount, spec, specCount,
              intensity, sampleRateHz, frameTimeNanos);

    if (pcm)   env->ReleaseFloatArrayElements(monoPcm,   const_cast<float*>(pcm),   JNI_ABORT);
    if (b)     env->ReleaseFloatArrayElements(bands,     const_cast<float*>(b),     JNI_ABORT);
    if (spec)  env->ReleaseFloatArrayElements(spectrum,  const_cast<float*>(spec),  JNI_ABORT);
}

extern "C" JNIEXPORT void JNICALL
Java_com_lumen_viz_ui_VulkanNative_destroy(JNIEnv* env, jobject thiz, jlong handle) {
    if (!handle) return;
    auto* r = reinterpret_cast<VulkanPresetRenderer*>(handle);
    r->release();
    delete r;
    if (g_renderer == r) g_renderer = nullptr;
}
