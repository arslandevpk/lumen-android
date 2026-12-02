// Adapted from Velo Visualiser by Rory Gallagher and contributors
// (https://github.com/rorygallagher2024/velo-visualiser), revision
// 1e7b5de5bc4c6f358680b999d74965d656150263.
// SPDX-License-Identifier: GPL-3.0-only

package com.lumen.viz.ui.velo

import kotlin.math.max
import kotlin.math.sqrt

internal class BeatPulse {
    @Volatile
    var envelope = 0f
        private set

    @Volatile
    var beatCount = 0
        private set

    private var detector = BassOnsetDetector()
    private var lastTimeSec = -1f

    @Synchronized
    fun reset() {
        detector = BassOnsetDetector()
        envelope = 0f
        beatCount = 0
        lastTimeSec = -1f
    }

    @Synchronized
    fun update(pcm: FloatArray, loudness: Float, timeSec: Float) {
        val dt = if (lastTimeSec < 0f) 0.016f else (timeSec - lastTimeSec).coerceIn(0f, 0.1f)
        lastTimeSec = timeSec
        if (detector.update(pcm, timeSec) && loudness > 0f) {
            envelope = loudness.coerceIn(0f, 1f)
            beatCount++
        } else {
            envelope = (envelope - dt * PUNCH_FALL).coerceAtLeast(0f)
        }
    }

    private companion object {
        const val PUNCH_FALL = 3.5f
    }
}

private class BassOnsetDetector {
    private var previousBass = 0f
    private var noiseFloor = 0f
    private var fluxPeak = 0f
    private var lastBeatSec = -1f

    fun update(pcm: FloatArray, timeSec: Float): Boolean {
        if (pcm.isEmpty()) return false

        var lowPassed = 0f
        var sumSquared = 0f
        for (sample in pcm) {
            lowPassed += LOW_PASS_ALPHA * (sample - lowPassed)
            sumSquared += lowPassed * lowPassed
        }
        val bass = sqrt(sumSquared / pcm.size)
        val flux = max(0f, bass - previousBass)
        previousBass = bass

        noiseFloor += (flux - noiseFloor) * if (flux > noiseFloor) NOISE_UP else NOISE_DOWN
        fluxPeak += (flux - fluxPeak) * if (flux > fluxPeak) PEAK_UP else PEAK_DOWN
        val dynamic = fluxPeak - noiseFloor
        val normalized = if (dynamic > MIN_DYNAMIC) {
            ((flux - noiseFloor) / dynamic).coerceIn(0f, 2f)
        } else {
            0f
        }

        val beat = normalized > NORM_THRESHOLD &&
            dynamic > MIN_DYNAMIC &&
            (lastBeatSec < 0f || timeSec - lastBeatSec > MIN_GAP_SEC)
        if (beat) lastBeatSec = timeSec
        return beat
    }

    private companion object {
        const val LOW_PASS_ALPHA = 0.025f
        const val NOISE_UP = 0.010f
        const val NOISE_DOWN = 0.080f
        const val PEAK_UP = 0.400f
        const val PEAK_DOWN = 0.020f
        const val MIN_DYNAMIC = 0.003f
        const val NORM_THRESHOLD = 0.35f
        const val MIN_GAP_SEC = 0.12f
    }
}
