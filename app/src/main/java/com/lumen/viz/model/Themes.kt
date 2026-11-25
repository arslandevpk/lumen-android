package com.lumen.viz.model

import androidx.compose.ui.graphics.Color

data class VizTheme(
    val id: String,
    val name: String,
    val stops: List<Color>,   // light -> mid -> deep
    val glow: Color,
)

object Themes {
    val seafoam = VizTheme("seafoam", "Seafoam",
        listOf(Color(0xFFd7f4ee), Color(0xFF6eb8ab), Color(0xFF1f4f4a)), Color(0xFF7dd3c7))
    val ember = VizTheme("ember", "Ember",
        listOf(Color(0xFFf6d6c8), Color(0xFFe07a5f), Color(0xFF7a3224)), Color(0xFFe07a5f))
    val ice = VizTheme("ice", "Ice",
        listOf(Color(0xFFe7f3fb), Color(0xFF7eafc8), Color(0xFF2d536c)), Color(0xFF8ecae6))
    val mono = VizTheme("mono", "Mono",
        listOf(Color(0xFFf4f4f5), Color(0xFFa1a1aa), Color(0xFF3f3f46)), Color(0xFFd4d4d8))
    val moss = VizTheme("moss", "Moss",
        listOf(Color(0xFFdcead6), Color(0xFF6b9a6e), Color(0xFF274a32)), Color(0xFF8fbc8f))

    val all = listOf(seafoam, ember, ice, mono, moss)
}

enum class VizMode(val label: String) {
    BARS("Bars"), ORBIT("Orbit"), PULSE("Pulse"), WAVE("Wave"),
    MIRROR("Mirror"), DOTS("Dots")
}

enum class AudioSource { DEMO, MIC, FILE, INTERNAL }
