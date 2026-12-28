package com.lumen.viz.ui

/**
 * Type-safe identifiers for the six standalone Vulkan presets.
 *
 * The [nativeId] strings intentionally contain the exact lowercase substrings
 * recognized by `VulkanPresetRenderer::initialize` in
 * `src/cpp/VulkanPresetRenderer.cpp`:
 * - default (no match) -> index 0 (Nebula Tunnel)
 * - contains `"ferrofluid"` -> index 1 (Liquid Ferrofluid)
 * - contains `"synthwave"` -> index 2 (Synthwave Horizon)
 * - contains `"particle"` -> index 3 (Particle Ocean)
 * - hyperspace and hyper_k select indices 4 and 5
 */
enum class VulkanPreset(
    val nativeId: String,
    val displayName: String,
    val nativeIndex: Int,
) {
    NEBULA_TUNNEL(
        nativeId = "vk_nebula_tunnel",
        displayName = "Nebula Tunnel",
        nativeIndex = 0,
    ),
    LIQUID_FERROFLUID(
        nativeId = "vk_liquid_ferrofluid",
        displayName = "Liquid Ferrofluid",
        nativeIndex = 1,
    ),
    SYNTHWAVE_HORIZON(
        nativeId = "vk_synthwave_horizon",
        displayName = "Synthwave Horizon",
        nativeIndex = 2,
    ),
    PARTICLE_OCEAN(
        nativeId = "vk_particle_ocean",
        displayName = "Particle Ocean",
        nativeIndex = 3,
    ),
    HYPERSPACE("vk_hyperspace", "Hyperspace", 4),
    HYPER_K("vk_hyper_k", "Hyper K", 5);

    companion object {
        val ALL: List<VulkanPreset> = values().toList()

        /**
         * Resolves a preset from an exact [nativeId], enum name, or case-insensitive
         * substring matching the native selection rules. Returns null when [id] is
         * blank or unrecognized if [strict] is true; otherwise defaults to [NEBULA_TUNNEL].
         */
        fun fromId(id: String?, strict: Boolean = false): VulkanPreset? {
            if (id.isNullOrBlank()) {
                return if (strict) null else NEBULA_TUNNEL
            }
            val normalized = id.trim().lowercase()
            values().firstOrNull {
                it.nativeId.equals(normalized, ignoreCase = true) ||
                    it.name.equals(normalized, ignoreCase = true)
            }?.let { return it }

            return when {
                normalized.contains("ferrofluid") -> LIQUID_FERROFLUID
                normalized.contains("synthwave") -> SYNTHWAVE_HORIZON
                normalized.contains("particle") -> PARTICLE_OCEAN
                normalized.contains("hyper_k") || normalized == "hyper k" -> HYPER_K
                normalized.contains("hyperspace") -> HYPERSPACE
                normalized.contains("nebula") -> NEBULA_TUNNEL
                strict -> null
                else -> NEBULA_TUNNEL
            }
        }
    }
}

/**
 * Categorized failure reasons surfaced by the Vulkan visualization subsystem.
 * The subsystem never silently falls back to a different visualization engine.
 */
enum class VulkanErrorCode {
    NATIVE_LIBRARY_LOAD_FAILED,
    VULKAN_INIT_FAILED,
    INVALID_SURFACE,
    RENDER_THREAD_FAILURE,
    INVALID_PRESET,
}

/**
 * Observable rendering state exposed for application integration.
 */
sealed class VulkanRenderState {
    object Idle : VulkanRenderState()
    data class Initializing(val preset: VulkanPreset) : VulkanRenderState()
    data class Rendering(val preset: VulkanPreset) : VulkanRenderState()
    data class Paused(val preset: VulkanPreset) : VulkanRenderState()
    data class Failed(
        val code: VulkanErrorCode,
        val message: String,
        val cause: Throwable? = null,
        val preset: VulkanPreset? = null,
    ) : VulkanRenderState()
}
