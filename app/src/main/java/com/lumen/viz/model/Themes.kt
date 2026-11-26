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
    val mono = VizTheme("mono", "Mono",
        listOf(Color(0xFFFFFFFF), Color(0xFFB8B8C2), Color(0xFF45454F)), Color(0xFFFFFFFF))
    val moss = VizTheme("moss", "Moss",
        listOf(Color(0xFFE2FF8A), Color(0xFF3EF25A), Color(0xFF00803A)), Color(0xFF6CFF4A))

    val all = listOf(seafoam, ember, ice, mono, moss)

    fun custom(low: Color, mid: Color, high: Color) = VizTheme("custom", "Mix", listOf(low, mid, high), mid)

    fun byId(id: String): VizTheme? = all.firstOrNull { it.id == id }
}

enum class VizMode(val label: String) {
    BARS("Bars"), ORBIT("Orbit"), PULSE("Pulse"), WAVE("Wave"),
    MIRROR("Mirror"), DOTS("Dots"), RIBBON("Stereo Ribbon"), PRISM("Prism"),
    CONSTELLATION("Constellation"), STARFIELD("Starfield"), REFLECTIONS("Reflections"),
    SLIPSTREAM("Slipstream"), ODYSSEY("Odyssey")
}

enum class AudioSource { DEMO, MIC, FILE, INTERNAL }
