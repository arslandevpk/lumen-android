package com.lumen.viz.audio
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class AudioResponseTest {
    @Test fun steppedTonesKeepHeadroomAtEveryFftSize() {
        for (size in intArrayOf(512, 1024, 2048)) {
            val levels = listOf(-65f, -50f, -35f, -25f, -18f).map { db ->
                val amplitude = 4f * 10f.pow(db / 20f)
                val samples = FloatArray(size) { i -> amplitude * sin(2 * PI * i / 16).toFloat() }
                val peakDb = 20f * log10(Fft.magnitudes(samples).maxOrNull()!!)
                val high = AudioResponse.level(peakDb, 6f)
                val previous = AudioResponse.level(peakDb, 5.5f)
                assertTrue(high - previous in 0f..0.008f)
                high
            }
            assertTrue(levels.first() > 0.2f)
            assertTrue(levels[2] - levels[1] > 0.15f)
            assertTrue(levels.last() < 0.92f)
        }
    }

    @Test fun beatAttackAndReleaseAreRefreshRateIndependent() {
        for (hz in intArrayOf(60, 90, 120)) {
            val dt = 1000f / hz
            var value = 0f
            repeat(hz / 10) { value += (1f - value) * AudioResponse.weight(dt, true) }
            assertEquals(1f - exp(-100f / 12f), value, 0.00001f)
            repeat(hz / 5) { value += -value * AudioResponse.weight(dt, false) }
            assertEquals((1f - exp(-100f / 12f)) * exp(-200f / 68f), value, 0.00001f)
        }
    }
}
