package com.lumen.viz.ui.velo

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

internal class PcmTransient {
    @Volatile
    var envelope = 0f
        private set

    private var previousSegmentRms = 0f
    private var initialized = false
    private var lastTimeSec = -1f

    fun reset() {
        envelope = 0f
        previousSegmentRms = 0f
        initialized = false
        lastTimeSec = -1f
    }

    fun update(pcm: FloatArray, timeSec: Float) {
        val dt = if (lastTimeSec < 0f) 0.016f else (timeSec - lastTimeSec).coerceIn(0f, 0.1f)
        lastTimeSec = timeSec
        if (pcm.isEmpty()) {
            updateEnvelope(0f, dt)
            previousSegmentRms = 0f
            initialized = true
            return
        }

        val segmentSize = (pcm.size / SEGMENTS).coerceAtLeast(1)
        var previousRms = previousSegmentRms
        var strongestRise = 0f
        var lastRms = 0f
        for (segment in 0 until SEGMENTS) {
            val start = segment * segmentSize
            if (start >= pcm.size) break
            val end = if (segment == SEGMENTS - 1) pcm.size else (start + segmentSize).coerceAtMost(pcm.size)
            var sumSquared = 0f
            for (i in start until end) sumSquared += pcm[i] * pcm[i]
            val rms = sqrt(sumSquared / (end - start))
            if (initialized) {
                val relativeRise = (rms - previousRms).coerceAtLeast(0f) / max(MIN_REFERENCE_RMS, previousRms)
                strongestRise = max(strongestRise, relativeRise)
            }
            previousRms = rms
            lastRms = rms
        }
        previousSegmentRms = lastRms
        initialized = true

        val target = ((strongestRise - RISE_THRESHOLD) / RISE_RANGE).coerceIn(0f, 1f)
        updateEnvelope(target, dt)
    }

    private fun updateEnvelope(target: Float, dt: Float) {
        val timeConstant = if (target > envelope) ATTACK_SEC else RELEASE_SEC
        val rate = 1f - exp(-dt / timeConstant)
        envelope += (target - envelope) * rate
    }

    private companion object {
        const val SEGMENTS = 4
        const val MIN_REFERENCE_RMS = 0.015f
        const val RISE_THRESHOLD = 0.25f
        const val RISE_RANGE = 1.0f
        const val ATTACK_SEC = 0.018f
        const val RELEASE_SEC = 0.11f
    }
}
