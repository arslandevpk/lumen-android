package com.lumen.viz.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VulkanAudioBridgeTest {

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonPositiveCapacity() {
        VulkanAudioBridge(capacitySamples = 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonPositiveMaxFrameSamples() {
        VulkanAudioBridge(maxFrameSamples = 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonPositiveSilenceFrameSamples() {
        VulkanAudioBridge(silenceFrameSamples = -4)
    }

    @Test
    fun deliversEachSampleOnceAndThenFallsBackToSilence() {
        val bridge = VulkanAudioBridge(
            capacitySamples = 16,
            maxFrameSamples = 4,
            silenceFrameSamples = 3,
            initialSampleRateHz = 48_000,
        )
        bridge.submitPcm(floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f), 48_000)

        val f1 = bridge.consumeForFrame()
        assertFalse(f1.isSilenceFallback)
        assertFalse(f1.isReset)
        assertArrayEquals(floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f), f1.pcm, 1e-6f)

        val f2 = bridge.consumeForFrame()
        assertFalse(f2.isSilenceFallback)
        assertArrayEquals(floatArrayOf(0.5f), f2.pcm, 1e-6f)

        val f3 = bridge.consumeForFrame()
        assertTrue(f3.isSilenceFallback)
        assertFalse(f3.isReset)
        assertEquals(3, f3.pcm.size)
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), f3.pcm, 0f)
        assertEquals(1L, bridge.underflowFramesTotal)
    }

    @Test
    fun dropOldestOverflowPreservesNewestSamples() {
        val bridge = VulkanAudioBridge(capacitySamples = 4, maxFrameSamples = 4, silenceFrameSamples = 2)
        bridge.submitPcm(floatArrayOf(0.1f, 0.2f, 0.3f), 48_000)
        bridge.submitPcm(floatArrayOf(0.4f, 0.5f, 0.6f), 48_000)

        assertEquals(2L, bridge.droppedSamplesTotal)
        val frame = bridge.consumeForFrame()
        assertEquals(2L, frame.droppedSamplesSinceLastFrame)
        assertArrayEquals(floatArrayOf(0.3f, 0.4f, 0.5f, 0.6f), frame.pcm, 1e-6f)
    }

    @Test
    fun chunkLargerThanCapacityKeepsTrailingWindow() {
        val bridge = VulkanAudioBridge(capacitySamples = 3, maxFrameSamples = 3, silenceFrameSamples = 2)
        bridge.submitPcm(floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f), 48_000)

        assertEquals(2L, bridge.droppedSamplesTotal)
        val frame = bridge.consumeForFrame()
        assertArrayEquals(floatArrayOf(0.3f, 0.4f, 0.5f), frame.pcm, 1e-6f)
    }

    @Test
    fun sanitizesNonFiniteAndOutOfRangeSamplesAndIntensity() {
        val bridge = VulkanAudioBridge(capacitySamples = 8, maxFrameSamples = 8, silenceFrameSamples = 2)
        bridge.submitPcm(
            floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -2.5f, 3.0f),
            48_000,
        )
        val frame = bridge.consumeForFrame()
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, -1f, 1f), frame.pcm, 0f)

        bridge.setIntensity(Float.NaN)
        assertEquals(0f, bridge.currentIntensity, 0f)
        bridge.setIntensity(1.8f)
        assertEquals(1f, bridge.currentIntensity, 0f)
        bridge.setIntensity(-0.4f)
        assertEquals(0f, bridge.currentIntensity, 0f)
    }

    @Test
    fun sampleRateChangeClearsPreviousBufferAndRejectsInvalidRate() {
        val bridge = VulkanAudioBridge(capacitySamples = 8, maxFrameSamples = 8, silenceFrameSamples = 2)
        bridge.submitPcm(floatArrayOf(0.2f, 0.3f), 48_000)
        bridge.submitPcm(floatArrayOf(0.9f), 4_000) // invalid (< 8000)
        assertEquals(48_000, bridge.currentSampleRateHz)
        assertEquals(2, bridge.bufferedSamples)

        bridge.submitPcm(floatArrayOf(0.7f), 44_100)
        assertEquals(44_100, bridge.currentSampleRateHz)
        val frame = bridge.consumeForFrame()
        assertEquals(44_100, frame.sampleRateHz)
        assertArrayEquals(floatArrayOf(0.7f), frame.pcm, 1e-6f)
    }

    @Test
    fun requestResetDeliversSingleEmptyFrame() {
        val bridge = VulkanAudioBridge(capacitySamples = 8, maxFrameSamples = 8, silenceFrameSamples = 2)
        bridge.submitPcm(floatArrayOf(0.5f, 0.6f), 48_000)
        bridge.requestReset()

        val resetFrame = bridge.consumeForFrame()
        assertTrue(resetFrame.isReset)
        assertEquals(0, resetFrame.pcm.size)

        val nextFrame = bridge.consumeForFrame()
        assertFalse(nextFrame.isReset)
        assertTrue(nextFrame.isSilenceFallback)
    }

    @Test
    fun pauseClearsBufferAndIgnoresSubmissionsUntilResumed() {
        val bridge = VulkanAudioBridge(capacitySamples = 8, maxFrameSamples = 8, silenceFrameSamples = 2)
        bridge.submitPcm(floatArrayOf(0.5f), 48_000)
        bridge.pause()
        bridge.submitPcm(floatArrayOf(0.9f), 48_000)
        assertEquals(0, bridge.bufferedSamples)

        val pausedFrame = bridge.consumeForFrame()
        assertTrue(pausedFrame.isSilenceFallback)

        bridge.resume()
        bridge.submitPcm(floatArrayOf(0.4f), 48_000)
        val resumedFrame = bridge.consumeForFrame()
        assertFalse(resumedFrame.isSilenceFallback)
        assertArrayEquals(floatArrayOf(0.4f), resumedFrame.pcm, 1e-6f)
    }
}
