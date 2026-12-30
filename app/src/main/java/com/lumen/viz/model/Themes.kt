package com.lumen.viz.model

import androidx.compose.ui.graphics.Color

data class VizTheme(
    val id: String,
    val name: String,
    val stops: List<Color>,   // low -> mid -> high
    val glow: Color,
)

object Themes {
    val seafoam = VizTheme("seafoam", "Seafoam",
        listOf(Color(0xFF7CFFF0), Color(0xFF00F0D0), Color(0xFF0088A8)), Color(0xFF00FFE6))
    val ember = VizTheme("ember", "Ember",
        listOf(Color(0xFFFFE27A), Color(0xFFFF4D1F), Color(0xFFB0004A)), Color(0xFFFF5A1F))
    val ice = VizTheme("ice", "Ice",
        listOf(Color(0xFFD6F4FF), Color(0xFF1FA8FF), Color(0xFF2236FF)), Color(0xFF2FC4FF))
    val mono = VizTheme("mono", "Yellow",
        listOf(Color(0xFFFFF7B0), Color(0xFFFFD928), Color(0xFFB87B00)), Color(0xFFFFE45C))
    val moss = VizTheme("moss", "Moss",
        listOf(Color(0xFFE2FF8A), Color(0xFF3EF25A), Color(0xFF00803A)), Color(0xFF6CFF4A))

    private fun pair(id: String, name: String, a: Color, b: Color) =
        VizTheme(id, name, listOf(a, androidx.compose.ui.graphics.lerp(a,b,.5f), b), b)
    val mixes = listOf(
        pair("lagoon", "Lavender and coral", Color(0xFFB69CFF), Color(0xFFFF806E)),
        pair("sunset", "Magenta and peach", Color(0xFFCE32B8), Color(0xFFFFB49A)),
        pair("electric", "Indigo and aqua", Color(0xFF6545D8), Color(0xFF89E9F8)),
        pair("aurora", "Plum and silver", Color(0xFF923B83), Color(0xFFD5DCEB))
    )
    val all = listOf(seafoam, ember, ice, mono, moss) + mixes

    fun custom(low: Color, mid: Color, high: Color) = VizTheme("custom", "Mix", listOf(low, mid, high), mid)

    fun byId(id: String): VizTheme? = all.firstOrNull { it.id == id }
}

enum class VizMode(val label: String) {
    BARS("Bars"), ORBIT("Orbit"), PULSE("Pulse"), WAVE("Wave"),
    MIRROR("Mirror"), DOTS("Dots"), RIBBON("Stereo Ribbon"), PRISM("Prism"),
    STARFIELD("Starfield"), REFLECTIONS("Reflections"),
    SLIPSTREAM("Slipstream"), ODYSSEY("Odyssey"),
    ELECTRIC_IRIS("Electric Iris"), AUDIO_WEB("Audio Web"),
    CHROMATIC_DOTS("Chromatic Dots"), STRANGE_ATTRACTOR("Strange Attractor"),
    POCKET_LED("Pocket LED"),
    NEBULA_TUNNEL("Nebula Tunnel"), LIQUID_FERROFLUID("Liquid Ferrofluid"),
    SYNTHWAVE_HORIZON("Synthwave Horizon"), PARTICLE_OCEAN("Particle Ocean"),
    HYPERSPACE("Hyperspace"), HYPER_K("Hyper K");

    // Temporarily disabled presets retain their IDs and renderer implementations.
    val isEnabled: Boolean get() = this != RIBBON && this != PRISM

    val usesVeloRenderer: Boolean
        get() = when (this) {
            STARFIELD, SLIPSTREAM, ODYSSEY, ELECTRIC_IRIS, AUDIO_WEB,
            CHROMATIC_DOTS, STRANGE_ATTRACTOR, POCKET_LED -> true
            else -> false
        }

    val usesVeloBeatPulse: Boolean
        get() = when (this) {
            SLIPSTREAM, ODYSSEY, ELECTRIC_IRIS, AUDIO_WEB, CHROMATIC_DOTS, STRANGE_ATTRACTOR -> true
            else -> false
        }

    val usesVulkanRenderer: Boolean
        get() = when (this) {
            NEBULA_TUNNEL, LIQUID_FERROFLUID, SYNTHWAVE_HORIZON, PARTICLE_OCEAN, HYPERSPACE, HYPER_K -> true
            else -> false
        }
}

enum class AudioSource { DEMO, MIC, FILE, INTERNAL }
