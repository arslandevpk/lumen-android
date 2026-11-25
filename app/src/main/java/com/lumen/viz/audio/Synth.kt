package com.lumen.viz.audio

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** Procedural spectrum + waveform so the visualizer is alive before any audio. Port of synth.ts. */
object Synth {

    fun spectrum(nowMs: Long, bins: Int, sensitivity: Float): FloatArray {
        val t = nowMs * 0.001
        val out = FloatArray(bins)
        val pulse = 0.58 + 0.42 * (0.5 + 0.5 * sin(t * 0.85))
        val kick = max(0.0, sin(t * 1.7))
        val kick2 = kick.pow(8)

        for (i in 0 until bins) {
            val n = i.toDouble() / bins
            val envelope = (1 - n).pow(1.28)
            val bass = 0.5 + 0.5 * sin(t * 1.35 + n * 1.8)
            val mid = 0.5 + 0.5 * sin(t * 2.6 + n * 9.4 + 1.1)
            val high = 0.5 + 0.5 * sin(t * 5.4 + n * 21 + 0.4)
            val shimmer = 0.5 + 0.5 * sin(t * 11 + n * 40)
            val energy = (bass * 0.5 + mid * 0.28 + high * 0.16 + shimmer * 0.06) * envelope * pulse
            val kickBoost = if (i < bins * 0.12) kick2 * (1 - i / (bins * 0.12)) * 0.55 else 0.0
            out[i] = min(1.0, (energy + kickBoost) * sensitivity).toFloat()
        }
        return out
    }

    fun wave(nowMs: Long, samples: Int, sensitivity: Float): FloatArray {
        val t = nowMs * 0.001
        val out = FloatArray(samples)
        for (i in 0 until samples) {
            val x = i.toDouble() / samples
            val a = sin(x * PI * 4 + t * 2.1) * 0.42
            val b = sin(x * PI * 11 + t * 3.4) * 0.18
            val c = sin(x * PI * 2 + t * 0.7) * 0.22
            out[i] = (0.5 + (a + b + c) * 0.72 * min(1.6, sensitivity.toDouble())).toFloat()
        }
        return out
    }
}

/** Log-spaced band averages from raw FFT magnitudes (0-255). Port of logAverage. */
fun logAverage(data: ByteArray, barCount: Int): FloatArray {
    val out = FloatArray(barCount)
    val n = data.size
    for (i in 0 until barCount) {
        val t0 = i.toDouble() / barCount
        val t1 = (i + 1).toDouble() / barCount
        val lo = (t0 * t0 * n).toInt()
        val hi = max(lo + 1, (t1 * t1 * n).toInt())
        var sum = 0
        for (j in lo until min(hi, n)) sum += data[j].toInt() and 0xFF
        out[i] = sum / (255f * (hi - lo))
    }
    return out
}
