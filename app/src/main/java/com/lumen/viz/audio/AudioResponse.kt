package com.lumen.viz.audio

import kotlin.math.exp
import kotlin.math.pow

internal object AudioResponse {
    const val STEPS = 24
    const val NEUTRAL = 12

    fun gain(step: Float): Float = 10f.pow((step - NEUTRAL) * 0.5f / 20f)

    // Preserve dynamic range and slider response while lifting quiet microphone samples.
    fun waveGain(peak: Float, sensitivity: Float): Float {
        if (!peak.isFinite() || peak < .00035f) return 0f
        return .35f * sensitivity / kotlin.math.sqrt(peak.coerceAtLeast(.01f))
    }

    fun level(db: Float, gainDb: Float): Float {
        val position = ((db + gainDb + 84f) / 84f).coerceIn(0f, 1f)
        return position * (1.15f - 0.15f * position)
    }

    fun weight(elapsedMs: Float, rising: Boolean): Float =
        1f - exp(-elapsedMs / if (rising) 12f else 68f)
}

// Android Visualizer returns overlapping snapshots, without PCM timestamps.
// Estimate the fresh tail from monotonic elapsed time, retaining fractional samples.
internal class SnapshotClock {
    private var last = 0L
    private var remainder = 0L
    fun reset() { last = 0; remainder = 0 }
    fun count(now: Long, rate: Int, available: Int): Int {
        if (rate <= 0 || available <= 0) return 0
        if (last == 0L) {
            last = now
            return minOf(available, rate / 120)
        }
        if (now <= last) return 0
        val ticks = (now - last).coerceAtMost(100_000_000L) * rate + remainder
        last = now
        remainder = ticks % 1_000_000_000L
        return minOf(available, (ticks / 1_000_000_000L).toInt())
    }
}
