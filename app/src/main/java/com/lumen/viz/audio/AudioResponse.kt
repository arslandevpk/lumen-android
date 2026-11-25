package com.lumen.viz.audio

import kotlin.math.exp
import kotlin.math.pow

internal object AudioResponse {
    const val STEPS = 24
    const val NEUTRAL = 12

    fun gain(step: Float): Float = 10f.pow((step - NEUTRAL) * 0.5f / 20f)

    fun level(db: Float, gainDb: Float): Float {
        val position = ((db + gainDb + 84f) / 84f).coerceIn(0f, 1f)
        return position * (1.15f - 0.15f * position)
    }

    fun weight(elapsedMs: Float, rising: Boolean): Float =
        1f - exp(-elapsedMs / if (rising) 12f else 68f)
}
