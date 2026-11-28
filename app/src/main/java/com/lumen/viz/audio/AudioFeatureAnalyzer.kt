package com.lumen.viz.audio

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

internal class AudioFeatureAnalyzer(
    private val bandCount: Int = AudioEngine.BARS,
    private val spectrumSize: Int = 128,
) {
    private val smoothBands = FloatArray(bandCount)
    private val smoothSpectrum = FloatArray(spectrumSize)

    fun reset() {
        smoothBands.fill(0f)
        smoothSpectrum.fill(0f)
    }

    fun bands(magnitudes: FloatArray, binHz: Float, sensitivity: Float, elapsedMs: Float): FloatArray {
        val lowHz = 60f
        val highHz = min(12_000f, binHz * magnitudes.size)
        val logarithmicRange = highHz / lowHz
        val gainDb = 20f * log10(sensitivity)
        val attack = AudioResponse.weight(elapsedMs, rising = true)
        val release = AudioResponse.weight(elapsedMs, rising = false)
        return FloatArray(bandCount) { i ->
            val start = lowHz * logarithmicRange.pow(i.toFloat() / bandCount) / binHz
            val end = lowHz * logarithmicRange.pow((i + 1f) / bandCount) / binHz
            val lo = start.roundToInt().coerceIn(1, magnitudes.lastIndex)
            val hi = end.roundToInt().coerceIn(lo + 1, magnitudes.size)
            var peak = 0f
            for (bin in lo until hi) peak = max(peak, magnitudes[bin])
            val db = 20f * log10(max(peak, 1e-9f))
            val response = AudioResponse.level(db, gainDb)
            val rate = if (response > smoothBands[i]) attack else release
            smoothBands[i] += (response - smoothBands[i]) * rate
            smoothBands[i]
        }
    }

    fun spectrum(magnitudes: FloatArray, sensitivity: Float, elapsedMs: Float): FloatArray {
        val gainDb = 20f * log10(sensitivity)
        return FloatArray(spectrumSize) { i ->
            val bin = ((i + 1f) * magnitudes.size / (spectrumSize + 1f))
                .toInt().coerceIn(1, magnitudes.lastIndex)
            val db = 20f * log10(max(magnitudes[bin], 1e-9f))
            val level = AudioResponse.level(db, gainDb)
            val rate = AudioResponse.weight(elapsedMs, rising = level > smoothSpectrum[i])
            smoothSpectrum[i] += (level - smoothSpectrum[i]) * rate
            smoothSpectrum[i]
        }
    }
}
