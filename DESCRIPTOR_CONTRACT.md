# Vulkan descriptor set contract

The shaders in `src/shaders/` can share one `VkDescriptorSetLayout` at set 0.
Each binding has `descriptorCount = 1` and `VK_SHADER_STAGE_FRAGMENT_BIT` visibility.

| Binding | Resource | Descriptor type | Data | Consumers |
|---|---|---|---|---|
| 0 | `SpectrumBuffer` | `VK_DESCRIPTOR_TYPE_STORAGE_BUFFER` | 128 read-only floats, 512 bytes | All four fragment shaders |
| 1 | `TimeUniform` | `VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER` | `float u_Time`, 4 bytes | `liquid_ferrofluid.frag` only |

**Resolved: binding 0 conflict.** `particle_ocean.vert` now generates positions
from `gl_VertexIndex` and no longer declares the `Transform` uniform buffer.
Neither vertex shader uses descriptors. Binding 0 is reserved for `SpectrumBuffer`.

## Push constants and drawing

The pipeline layout needs a fragment push-constant range at offset 0, size
16 bytes. `PushConstants.u_Params` is a `vec4` containing beat, gain,
intensity and elapsed seconds, in that order. This fits Vulkan's guaranteed
128-byte minimum. Push constants do not use a descriptor binding.

Particle Ocean uses a four-vertex triangle strip with `firstVertex = 0`.
It requires no vertex attributes.

## Verification and ownership

The previous out-of-band test rebuilt and validated all six SPIR-V binaries
in `assets/vulkan/`, linked all four stage pairs, and rendered each preset
using Mesa software Vulkan (Lavapipe) with synthetic audio. The test used
16-byte fragment push constants and the four-vertex Particle Ocean setup.

The Android host and CI still need to verify:

- Creation of the set 0 `VkDescriptorSetLayout`, its inclusion in the pipeline
  layout, descriptor pool and set allocation, descriptor updates and binding.
- Submission of the 16-byte fragment range via `vkCmdPushConstants` before drawing.
- Rendering and performance on Android Vulkan hardware.
