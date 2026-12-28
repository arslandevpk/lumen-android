package com.lumen.viz.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VulkanAudioBridgeTest {
    @Test fun burstIsDeliveredOnceAcrossFrames() {
        val b = VulkanAudioBridge()
        val start = 1_000_000_000L
        b.consumeForFrame(start)
        val input = FloatArray(1920) { it / 1920f }
        b.submitPcm(input, 48000)
        for (i in 0..3) {
            val frame = b.consumeForFrame(start + (i+1)*10_000_000L)
            assertArrayEquals(input.copyOfRange(i*480, (i+1)*480), frame.pcm, 0f)
        }
        assertEquals(0, b.bufferedSamples)
    }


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

    @Test
    fun underflowSilenceFollows30_60_90_120FpsAt48kHzWithFractionalRemainder() {
        fun collectSamples(frameDeltaNanos: Long, frameCount: Int, rateHz: Int): List<Int> {
            val bridge = VulkanAudioBridge(
                capacitySamples = 16,
                maxFrameSamples = 4_800,
                silenceFrameSamples = 512,
                initialSampleRateHz = rateHz,
            )
            var t = 1_000_000_000L
            // Initial frame sets baseline timestamp deterministically.
            bridge.consumeForFrame(t)
            return List(frameCount) {
                t += frameDeltaNanos
                val frame = bridge.consumeForFrame(t)
                assertTrue(frame.isSilenceFallback)
                frame.silenceSampleCount
            }
        }

        // 48 kHz: 30 FPS -> 1600, 60 FPS -> 800, 120 FPS -> 400
        assertEquals(listOf(1600, 1600, 1600), collectSamples(33_333_333L, 3, 48_000).map { if (it in 1599..1601) 1600 else it })
        assertEquals(listOf(800, 800, 800), collectSamples(16_666_667L, 3, 48_000))
        assertEquals(listOf(400, 400, 400), collectSamples(8_333_333L, 3, 48_000).map { if (it in 399..401) 400 else it })

        // 90 FPS at 48 kHz: 533.333... samples/frame -> sum over exact 33,333,334 ns == 1600
        val bridge90 = VulkanAudioBridge(
            capacitySamples = 16,
            maxFrameSamples = 4_800,
            silenceFrameSamples = 512,
            initialSampleRateHz = 48_000,
        )
        var t90 = 1_000_000_000L
        bridge90.consumeForFrame(t90)
        val deltas = listOf(11_111_111L, 11_111_111L, 11_111_112L)
        val ninety = deltas.map { dt ->
            t90 += dt
            bridge90.consumeForFrame(t90).silenceSampleCount
        }
        assertEquals(listOf(533, 533, 534), ninety)
        assertEquals(1600, ninety.sum())
    }

    @Test
    fun underflowSilenceHandles44_1kHzFractionalAccumulation() {
        val bridge = VulkanAudioBridge(initialSampleRateHz = 44_100)
        var t = 1_000_000_000L
        bridge.consumeForFrame(t)

        t += 16_666_667L // 60 FPS at 44.1 kHz -> ~735 samples
        val f60 = bridge.consumeForFrame(t)
        assertEquals(735, f60.silenceSampleCount)

        // Two 120 FPS frames at 44.1 kHz -> 367.5 * 2 = 735 samples
        t += 8_333_333L
        val a = bridge.consumeForFrame(t).silenceSampleCount
        t += 8_333_334L
        val b = bridge.consumeForFrame(t).silenceSampleCount
        assertEquals(735, a + b)
    }

    @Test
    fun duplicateAndBackwardsTimestampsDoNotResetOrAdvanceDsp() {
        val bridge = VulkanAudioBridge(initialSampleRateHz = 48_000)
        val t0 = 1_000_000_000L
        bridge.consumeForFrame(t0)

        val dup = bridge.consumeForFrame(t0)
        assertFalse(dup.isReset)
        assertTrue(dup.isSilenceFallback)
        assertEquals(1, dup.silenceSampleCount)

        val back = bridge.consumeForFrame(t0 - 1_000_000L)
        assertFalse(back.isReset)
        assertTrue(back.isSilenceFallback)
        assertEquals(1, back.silenceSampleCount)
    }

    @Test
    fun longFrameGapIsClampedToMaxFrameDelta() {
        val bridge = VulkanAudioBridge(
            initialSampleRateHz = 48_000,
            maxSilenceFrameSamples = 6_000,
            maxFrameDeltaNanos = 100_000_000L, // 100 ms -> 4800 samples at 48 kHz
        )
        bridge.consumeForFrame(1_000_000_000L)
        val afterGap = bridge.consumeForFrame(5_000_000_000L) // 4 s gap
        assertEquals(4_800, afterGap.silenceSampleCount)
    }

    @Test
    fun jitterGraceAvoidsSpuriousSilenceWhileSustainedPartialUnderflowPads() {
        val bridge = VulkanAudioBridge(
            capacitySamples = 4_096,
            maxFrameSamples = 2_048,
            initialSampleRateHz = 48_000,
        )
        var t = 1_000_000_000L
        bridge.consumeForFrame(t)

        // Frame 1: brief jitter shortfall (700 vs 800 expected) -> no padding yet
        bridge.submitPcm(FloatArray(700) { 0.25f }, 48_000)
        t += 16_666_667L
        val f1 = bridge.consumeForFrame(t)
        assertEquals(700, f1.realSampleCount)
        assertEquals(0, f1.silenceSampleCount)
        assertEquals(700, f1.pcm.size)

        // Frame 2: sustained shortfall (300 vs 800 expected) -> pads remaining 500 with zeros
        bridge.submitPcm(FloatArray(300) { 0.5f }, 48_000)
        t += 16_666_667L
        val f2 = bridge.consumeForFrame(t)
        assertEquals(300, f2.realSampleCount)
        assertEquals(500, f2.silenceSampleCount)
        assertEquals(800, f2.pcm.size)
        assertEquals(0.5f, f2.pcm[299], 1e-6f)
        assertEquals(0f, f2.pcm[300], 0f)
        assertEquals(0f, f2.pcm[799], 0f)
    }

    @Test
    fun pauseResumeAndRateChangeResetFrameTiming() {
        val bridge = VulkanAudioBridge(silenceFrameSamples = 512, initialSampleRateHz = 48_000)
        bridge.consumeForFrame(1_000_000_000L)
        bridge.pause()
        bridge.resume()
        // First frame after resume uses deterministic baseline silence instead of huge delta.
        val afterResume = bridge.consumeForFrame(2_000_000_000L)
        assertEquals(512, afterResume.silenceSampleCount)

        bridge.submitPcm(FloatArray(100) { 0.1f }, 44_100) // triggers rate change timing reset
        bridge.consumeForFrame()
        val afterRateChange = bridge.consumeForFrame(3_000_000_000L)
        assertEquals(512, afterRateChange.silenceSampleCount)
    }
}
