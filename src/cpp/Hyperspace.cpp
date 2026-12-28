#include "VulkanPresetRenderer.h"
#include <algorithm>
#include <cmath>
#include <stdexcept>

static void requireVk(VkResult r) {
  if (r != VK_SUCCESS)
    throw std::runtime_error("Hyperspace Vulkan result " + std::to_string(r));
}

void VulkanPresetRenderer::dropHistory() {
  for (auto &h : history) {
    vkDestroyFramebuffer(device_, h.framebuffer, nullptr);
    vkDestroyImageView(device_, h.view, nullptr);
    vkDestroyImage(device_, h.image, nullptr);
    vkFreeMemory(device_, h.memory, nullptr);
    h = {};
  }
  vkDestroySampler(device_, sampler, nullptr);
  vkDestroyRenderPass(device_, historyPass, nullptr);
  sampler = {};
  historyPass = {};
  fresh = true;
  readIndex = 0;
}

void VulkanPresetRenderer::createHistory() {
  VkSamplerCreateInfo sc{};
  sc.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
  sc.minFilter = sc.magFilter = VK_FILTER_LINEAR;
  sc.addressModeU = sc.addressModeV = sc.addressModeW =
      VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
  requireVk(vkCreateSampler(device_, &sc, nullptr, &sampler));
  VkPhysicalDeviceMemoryProperties props{};
  vkGetPhysicalDeviceMemoryProperties(physicalDevice_, &props);
  for (unsigned i = 0; i < 2; i++) {
    auto &h = history[i];
    VkImageCreateInfo im{};
    im.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    im.imageType = VK_IMAGE_TYPE_2D;
    im.format = swapchainFormat_;
    im.extent = {width_, height_, 1};
    im.arrayLayers = im.mipLevels = 1;
    im.samples = VK_SAMPLE_COUNT_1_BIT;
    im.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    requireVk(vkCreateImage(device_, &im, nullptr, &h.image));
    VkMemoryRequirements req{};
    vkGetImageMemoryRequirements(device_, h.image, &req);
    VkMemoryAllocateInfo alloc{};
    alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    alloc.allocationSize = req.size;
    auto &m = alloc.memoryTypeIndex;
    for (; m < props.memoryTypeCount; m++)
      if ((req.memoryTypeBits & (1u << m)) &&
          (props.memoryTypes[m].propertyFlags &
           VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))
        break;
    if (m == props.memoryTypeCount)
      throw std::runtime_error("No feedback image memory");
    requireVk(vkAllocateMemory(device_, &alloc, nullptr, &h.memory));
    requireVk(vkBindImageMemory(device_, h.image, h.memory, 0));
    VkImageViewCreateInfo v{};
    v.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    v.image = h.image;
    v.format = im.format;
    v.viewType = VK_IMAGE_VIEW_TYPE_2D;
    v.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    requireVk(vkCreateImageView(device_, &v, nullptr, &h.view));
    VkFramebufferCreateInfo fb{};
    fb.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
    fb.renderPass = historyPass;
    fb.attachmentCount = fb.layers = 1;
    fb.pAttachments = &h.view;
    fb.width = width_;
    fb.height = height_;
    requireVk(vkCreateFramebuffer(device_, &fb, nullptr, &h.framebuffer));
    VkDescriptorImageInfo info{sampler, h.view,
                               VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    VkWriteDescriptorSet write{};
    write.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    write.dstSet = i ? otherSet : descriptorSet_;
    write.dstBinding = 2;
    write.descriptorCount = 1;
    write.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    write.pImageInfo = &info;
    vkUpdateDescriptorSets(device_, 1, &write, 0, nullptr);
  }
}

// Rovastar / Geiss. The original stereo dots use a delayed mono pair here.
void VulkanPresetRenderer::drawHyper(VkCommandBuffer command,
                                     VkRenderPassBeginInfo display) {
  const bool k = presetIndex_ == 5;
  float dt = prevTime > 0
                 ? std::clamp(float(elapsedTime_ - prevTime), .004f, .05f)
                 : 1.f / 60;
  prevTime = elapsedTime_;
  float gain = dsp.getGain() * smoothedGain_;
  float bands[] = {dsp.getBass(), dsp.getMid(), dsp.getTreble()};
  for (int i = 0; i < 3; i++) {
    bands[i] = std::clamp(bands[i] * gain * 3.f, 0.f, 2.5f);
    attenuated[i] += (bands[i] - attenuated[i]) * (1 - std::exp(-dt / .22f));
  }
  float energy = 1 + 1.2f * bands[0] + .4f * attenuated[0] +
                 .1f * (bands[1] + bands[2] + attenuated[1] + attenuated[2]);
  float zoom = std::min(12.f, .05f * dt * std::pow(energy, 6.f));

  float pcm[512];
  float last = 0;
  for (unsigned i = 0; i < 512; i++) {
    last = .6f * last + .4f * dsp.recent(i);
    pcm[i] = std::clamp(last * gain * 2.905229f, -2.f, 2.f);
  }
  float *v = static_cast<float *>(vertices.mapped) + 8;
  float x1 = 0, x2 = 0, y1 = 0, y2 = 0;
  const float side = std::min(width_, height_);
  float size = std::max(1.2f, side * .0018f);
  for (int i = 0; i < 480; i++) {
    float x = k ? (-1 + 2.f * i / 480 + .44f * pcm[i + 25]) : pcm[i];
    float y = k ? .47f * pcm[i] : pcm[i + 32];
    if (k && i >= 2) {
      x = .375f * x + .625f * (2 * x1 - x2);
      y = .375f * y + .625f * (2 * y1 - y2);
    }
    x2 = x1;
    x1 = x;
    y2 = y1;
    y1 = y;
    float u = .5f + x * (k ? .5f : .24f * side / width_);
    float w = .5f - y * (k ? .5f : .24f * side / height_);
    // Repeat corners to join independent dot quads with degenerate triangles.
    for (int j : {0, 0, 1, 2, 3, 3}) {
      *v++ = u + ((j & 1) ? size : -size) / width_;
      *v++ = w + ((j & 2) ? size : -size) / height_;
    }
  }
  if (fresh) {
    VkImageMemoryBarrier b{};
    b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    b.image = history[readIndex].image;
    b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    b.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                         VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, 0, nullptr,
                         0, nullptr, 1, &b);
  }
  VkDeviceSize offset = 0;
  vkCmdBindVertexBuffers(command, 0, 1, &vertices.handle, &offset);
  vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_GRAPHICS,
                    graphicsPipeline_);
  auto draw = [&](int phase) {
    float data[] = {float(phase + (k ? 4 : 0)), zoom, bands[0],
                    float(elapsedTime_)};
    vkCmdPushConstants(command, pipelineLayout_, VK_SHADER_STAGE_FRAGMENT_BIT,
                       0, sizeof data, data);
    vkCmdDraw(command, phase == 1 ? 480 * 6 : 4, 1, phase == 1 ? 4 : 0, 0);
  };
  auto begin = [&](VkRenderPassBeginInfo &pass) {
    vkCmdBeginRenderPass(command, &pass, VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindDescriptorSets(
        command, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout_, 0, 1,
        readIndex ? &otherSet : &descriptorSet_, 0, nullptr);
  };
  auto offscreen = display;
  offscreen.renderPass = historyPass;
  offscreen.framebuffer = history[1 - readIndex].framebuffer;
  begin(offscreen);
  draw(fresh ? 3 : 0);
  draw(1);
  vkCmdEndRenderPass(command);
  fresh = false;
  readIndex = 1 - readIndex;
  VkImageMemoryBarrier barrier{};
  barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
  barrier.oldLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
  barrier.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
  barrier.image = history[readIndex].image;
  barrier.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
  barrier.srcQueueFamilyIndex = barrier.dstQueueFamilyIndex =
      VK_QUEUE_FAMILY_IGNORED;
  barrier.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
  barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
  vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                       VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, 0, nullptr, 0,
                       nullptr, 1, &barrier);
  begin(display);
  draw(2);
  vkCmdEndRenderPass(command);
}
