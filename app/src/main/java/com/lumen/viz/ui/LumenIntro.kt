package com.lumen.viz.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

internal const val LUMEN_INTRO_MS = 3300L

@Composable
internal fun LumenIntro(elapsedMs: Long, modifier: Modifier) {
    VeloParticleSurface(mode = null, frame = null, frameTimeMs = elapsedMs, modifier = modifier)
}
