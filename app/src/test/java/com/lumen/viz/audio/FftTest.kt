package com.lumen.viz.audio

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FftTest {
    private val sizes = intArrayOf(512, 1024, 2048)

    @Test
    fun silenceProducesZeroMagnitudes() {
        for (size in sizes) {
            val magnitudes = Fft.magnitudes(FloatArray(size))
            assertEquals(size / 2, magnitudes.size)
            assertTrue("Silence should produce zero output at FFT $size", magnitudes.all { it == 0f })
        }
    }

    @Test
    fun tonePeaksAtItsExpectedBin() {
        for (size in sizes) {
            val expectedBin = size / 16
            val samples = FloatArray(size) { index ->
                sin(2 * PI * expectedBin * index / size).toFloat()
            }
            val magnitudes = Fft.magnitudes(samples)
            val strongestBin = magnitudes.indices.maxByOrNull { magnitudes[it] }
            assertEquals("Tone peak at FFT $size", expectedBin, strongestBin)
            assertTrue("Tone should produce a measurable peak", magnitudes[expectedBin] > 0.2f)
        }
    }
}
