package com.lumen.viz.ui

/**
 * Clean producer interface for feeding raw mono PCM samples into the
 * standalone Vulkan visualization subsystem without coupling to any specific
 * audio capture engine.
 *
 * Contract:
 * - Supply fresh mono float samples normalized to `[-1f, 1f]`.
 * - Each submitted sample is delivered to the native DSP at most once.
 * - Non-finite values (`NaN`, `±Infinity`) are replaced with `0f`; out-of-range
 *   values are clamped to `[-1f, 1f]`.
 * - [sampleRateHz] must lie in `[8000, 384000]` to match native
 *   `AudioDSPProcessor::process`.
 */
interface VulkanAudioSink {
    fun submitPcm(samples: FloatArray, offset: Int, length: Int, sampleRateHz: Int)
    fun submitPcm(samples: FloatArray, sampleRateHz: Int) =
        submitPcm(samples, 0, samples.size, sampleRateHz)

    fun setIntensity(intensity: Float)
    fun requestReset()
    fun clear()
}

/**
 * Snapshot returned to the single rendering thread by [VulkanAudioBridge.consumeForFrame].
 *
 * Ownership: [pcm] is owned by the [VulkanAudioBridge] and reused across frames
 * on the render thread. Do not retain references past the current `render()` call
 * and do not mutate [pcm].
 */
class VulkanAudioFrame internal constructor(
    val pcm: FloatArray,
    val sampleRateHz: Int,
    val intensity: Float,
    val isSilenceFallback: Boolean,
    val isReset: Boolean,
    val droppedSamplesSinceLastFrame: Long,
    val realSampleCount: Int = if (isSilenceFallback || isReset) 0 else pcm.size,
    val silenceSampleCount: Int = if (isSilenceFallback) pcm.size else 0,
)

/**
 * Thread-safe, bounded ring-buffer bridge from an arbitrary audio producer
 * thread to the single Vulkan rendering thread.
 *
 * Timing and buffering policy:
 * - Does NOT perform FFT, windowing, band extraction, or beat detection. All
 *   analysis remains in native `AudioDSPProcessor` (1024-point Hann FFT, hop 512,
 *   128 spectrum bins, 48 bands).
 * - Overflow policy: **drop-oldest** to preserve minimum visual latency for
 *   live audio. Dropped sample counts are tracked for diagnostics.
 * - Underflow policy: when [consumeForFrame] receives a monotonic
 *   `frameTimeNanos`, required silence duration is computed from the elapsed
 *   frame delta and active sample rate (preserving fractional sample remainders
 *   across frames, clamping gaps above [maxFrameDeltaNanos]). Complete underflow
 *   emits a reusable zero-filled slice (at least 1 sample to prevent accidental
 *   native DSP reset). Brief 1-frame producer jitter with real samples present
 *   does not emit spurious silence; sustained partial underflow (>=
 *   [PARTIAL_UNDERFLOW_GRACE_FRAMES] consecutive short frames) pads the deficit
 *   with zeros.
 * - Reset policy: [requestReset] schedules a single empty-PCM frame so the
 *   native DSP intentionally resets its analysis state.
 * - Sample-rate changes: clears queued samples and resets fractional timing
 *   state so mixed sample rates are never fed together into the native DSP.
 * - Zero external Android dependencies so this class can be unit-tested on JVM.
 */
class VulkanAudioBridge(
    val capacitySamples: Int = DEFAULT_CAPACITY_SAMPLES,
    val maxFrameSamples: Int = DEFAULT_MAX_FRAME_SAMPLES,
    val silenceFrameSamples: Int = DEFAULT_SILENCE_FRAME_SAMPLES,
    initialSampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    val maxSilenceFrameSamples: Int = DEFAULT_MAX_SILENCE_FRAME_SAMPLES,
    val maxFrameDeltaNanos: Long = DEFAULT_MAX_FRAME_DELTA_NANOS,
) : VulkanAudioSink {

    private val lock = Any()
    private val ring = FloatArray(
        capacitySamples.also {
            require(it > 0) { "capacitySamples must be > 0, got $it" }
        },
    )
    private var readIndex = 0
    private var writeIndex = 0
    private var bufferedCount = 0

    private var sampleRateHz: Int = normalizeSampleRate(initialSampleRateHz)
    private var intensity: Float = DEFAULT_INTENSITY
    private var paused: Boolean = false
    private var resetPending: Boolean = false
    private var droppedSamplesPending: Long = 0L
    private var totalDroppedSamples: Long = 0L
    private var silenceUnderflowFrames: Long = 0L

    // Render-thread-only timing state and reusable arrays (zero steady-state GC).
    private var lastFrameTimeNanos: Long = NO_TIMESTAMP
    private var fractionalSampleRemainder: Double = 0.0
    private var consecutiveShortFrames: Int = 0
    private var silenceScratch = FloatArray(
        silenceFrameSamples.also {
            require(it > 0) { "silenceFrameSamples must be > 0, got $it" }
        },
    )
    private var cachedOutArray = FloatArray(0)

    init {
        require(maxFrameSamples > 0) { "maxFrameSamples must be > 0, got $maxFrameSamples" }
        require(maxSilenceFrameSamples > 0) { "maxSilenceFrameSamples must be > 0, got $maxSilenceFrameSamples" }
        require(maxFrameDeltaNanos > 0L) { "maxFrameDeltaNanos must be > 0, got $maxFrameDeltaNanos" }
    }

    val bufferedSamples: Int
        get() = synchronized(lock) { bufferedCount }

    val currentSampleRateHz: Int
        get() = synchronized(lock) { sampleRateHz }

    val currentIntensity: Float
        get() = synchronized(lock) { intensity }

    val isPaused: Boolean
        get() = synchronized(lock) { paused }

    val droppedSamplesTotal: Long
        get() = synchronized(lock) { totalDroppedSamples }

    val underflowFramesTotal: Long
        get() = synchronized(lock) { silenceUnderflowFrames }

    override fun submitPcm(samples: FloatArray, offset: Int, length: Int, sampleRateHz: Int) {
        if (length <= 0 || offset < 0 || offset >= samples.size) return
        val clampedLength = length.coerceAtMost(samples.size - offset)
        if (clampedLength <= 0) return

        val validRate = normalizeSampleRateOrNull(sampleRateHz) ?: return

        synchronized(lock) {
            if (paused) return

            if (this.sampleRateHz != validRate) {
                clearBufferLocked()
                resetTimingLocked()
                this.sampleRateHz = validRate
            }

            var srcStart = offset
            var copyLen = clampedLength
            if (copyLen > capacitySamples) {
                val skip = (copyLen - capacitySamples).toLong()
                srcStart += (copyLen - capacitySamples)
                copyLen = capacitySamples
                droppedSamplesPending += skip
                totalDroppedSamples += skip
            }

            val overflow = (bufferedCount + copyLen) - capacitySamples
            if (overflow > 0) {
                readIndex = (readIndex + overflow) % capacitySamples
                bufferedCount -= overflow
                droppedSamplesPending += overflow.toLong()
                totalDroppedSamples += overflow.toLong()
            }

            for (i in 0 until copyLen) {
                ring[writeIndex] = sanitizeSample(samples[srcStart + i])
                writeIndex = (writeIndex + 1) % capacitySamples
            }
            bufferedCount += copyLen
        }
    }

    override fun setIntensity(intensity: Float) {
        val clean = sanitizeIntensity(intensity)
        synchronized(lock) {
            this.intensity = clean
        }
    }

    override fun requestReset() {
        synchronized(lock) {
            clearBufferLocked()
            resetTimingLocked()
            resetPending = true
        }
    }

    override fun clear() {
        synchronized(lock) {
            clearBufferLocked()
            resetTimingLocked()
        }
    }

    fun pause() {
        synchronized(lock) {
            paused = true
            clearBufferLocked()
            resetTimingLocked()
        }
    }

    fun resume() {
        synchronized(lock) {
            paused = false
            resetTimingLocked()
        }
    }

    /**
     * Drains up to [maxFrameSamples] fresh mono PCM samples for the current
     * render frame. Must be called only from the single rendering thread.
     *
     * When [frameTimeNanos] is positive and monotonic, underflow silence length
     * matches the elapsed frame duration at [currentSampleRateHz], preserving
     * fractional sample remainders across frames.
     */
    fun consumeForFrame(frameTimeNanos: Long = NO_TIMESTAMP): VulkanAudioFrame {
        synchronized(lock) {
            val rate = sampleRateHz
            val currentInt = intensity
            val dropped = droppedSamplesPending
            droppedSamplesPending = 0L

            if (resetPending) {
                resetPending = false
                resetTimingLocked()
                return VulkanAudioFrame(
                    pcm = EMPTY_PCM,
                    sampleRateHz = rate,
                    intensity = currentInt,
                    isSilenceFallback = false,
                    isReset = true,
                    droppedSamplesSinceLastFrame = dropped,
                    realSampleCount = 0,
                    silenceSampleCount = 0,
                )
            }

            val expectedSamples = computeExpectedSamplesLocked(frameTimeNanos, rate)

            if (paused || bufferedCount == 0) {
                consecutiveShortFrames = 0
                silenceUnderflowFrames++
                val silenceCount = expectedSamples.coerceIn(MIN_SILENCE_SAMPLES, maxSilenceFrameSamples)
                val out = getZeroedSilenceBuffer(silenceCount)
                return VulkanAudioFrame(
                    pcm = out,
                    sampleRateHz = rate,
                    intensity = currentInt,
                    isSilenceFallback = true,
                    isReset = false,
                    droppedSamplesSinceLastFrame = dropped,
                    realSampleCount = 0,
                    silenceSampleCount = silenceCount,
                )
            }

            // Pace large AudioRecord bursts instead of draining then inserting false silence.
            val budget = if (frameTimeNanos > NO_TIMESTAMP) {
                maxOf(expectedSamples, bufferedCount - sampleRateHz / 10)
            } else maxFrameSamples
            val realCount = minOf(bufferedCount, budget, maxFrameSamples)
            val isShort = frameTimeNanos > NO_TIMESTAMP && realCount < expectedSamples
            if (isShort) {
                consecutiveShortFrames++
            } else {
                consecutiveShortFrames = 0
            }

            val padCount = if (
                isShort && consecutiveShortFrames >= PARTIAL_UNDERFLOW_GRACE_FRAMES
            ) {
                (expectedSamples - realCount).coerceAtMost(maxSilenceFrameSamples - realCount).coerceAtLeast(0)
            } else {
                0
            }

            val totalCount = realCount + padCount
            val out = getOutputBuffer(totalCount)

            for (i in 0 until realCount) {
                out[i] = ring[readIndex]
                readIndex = (readIndex + 1) % capacitySamples
            }
            bufferedCount -= realCount

            for (i in realCount until totalCount) {
                out[i] = 0f
            }

            if (padCount > 0) {
                silenceUnderflowFrames++
            }

            return VulkanAudioFrame(
                pcm = out,
                sampleRateHz = rate,
                intensity = currentInt,
                isSilenceFallback = false,
                isReset = false,
                droppedSamplesSinceLastFrame = dropped,
                realSampleCount = realCount,
                silenceSampleCount = padCount,
            )
        }
    }

    private fun computeExpectedSamplesLocked(frameTimeNanos: Long, rateHz: Int): Int {
        if (frameTimeNanos <= NO_TIMESTAMP) {
            return silenceFrameSamples
        }
        val prev = lastFrameTimeNanos
        if (prev <= NO_TIMESTAMP) {
            lastFrameTimeNanos = frameTimeNanos
            fractionalSampleRemainder = 0.0
            return silenceFrameSamples
        }
        if (frameTimeNanos <= prev) {
            // Duplicate or backwards timestamp: avoid advancing DSP time.
            return MIN_SILENCE_SAMPLES
        }
        val deltaNanos = (frameTimeNanos - prev).coerceAtMost(maxFrameDeltaNanos)
        lastFrameTimeNanos = frameTimeNanos
        val exact = (deltaNanos.toDouble() * rateHz.toDouble()) / NANOS_PER_SECOND + fractionalSampleRemainder
        val whole = exact.toInt().coerceIn(MIN_SILENCE_SAMPLES, maxSilenceFrameSamples)
        fractionalSampleRemainder = (exact - whole).coerceIn(-1.0, 1.0)
        return whole
    }

    private fun getZeroedSilenceBuffer(count: Int): FloatArray {
        if (silenceScratch.size == count) {
            return silenceScratch
        }
        // Only called on render thread; zero-filled on allocation.
        return FloatArray(count).also { silenceScratch = it }
    }

    private fun getOutputBuffer(count: Int): FloatArray {
        if (cachedOutArray.size == count) {
            return cachedOutArray
        }
        return FloatArray(count).also { cachedOutArray = it }
    }

    private fun clearBufferLocked() {
        readIndex = 0
        writeIndex = 0
        bufferedCount = 0
    }

    private fun resetTimingLocked() {
        lastFrameTimeNanos = NO_TIMESTAMP
        fractionalSampleRemainder = 0.0
        consecutiveShortFrames = 0
    }

    companion object {
        const val NO_TIMESTAMP = 0L
        const val NANOS_PER_SECOND = 1_000_000_000.0
        const val MIN_SAMPLE_RATE_HZ = 8_000
        const val MAX_SAMPLE_RATE_HZ = 384_000
        const val DEFAULT_SAMPLE_RATE_HZ = 48_000
        const val DEFAULT_CAPACITY_SAMPLES = 16_384 // ~341 ms at 48 kHz
        const val DEFAULT_MAX_FRAME_SAMPLES = 2_048 // ~42.6 ms at 48 kHz
        const val DEFAULT_SILENCE_FRAME_SAMPLES = 512 // fallback when no timestamp supplied
        const val DEFAULT_MAX_SILENCE_FRAME_SAMPLES = 4_800 // 100 ms at 48 kHz
        const val DEFAULT_MAX_FRAME_DELTA_NANOS = 100_000_000L // 100 ms clamp
        const val PARTIAL_UNDERFLOW_GRACE_FRAMES = 2
        const val MIN_SILENCE_SAMPLES = 1
        const val DEFAULT_INTENSITY = 1.0f

        val EMPTY_PCM = FloatArray(0)
        val EMPTY_BANDS = FloatArray(0)
        val EMPTY_SPECTRUM = FloatArray(0)

        fun sanitizeSample(value: Float): Float =
            when {
                !value.isFinite() -> 0f
                value < -1f -> -1f
                value > 1f -> 1f
                else -> value
            }

        fun sanitizeIntensity(value: Float): Float =
            when {
                !value.isFinite() -> 0f
                value < 0f -> 0f
                value > 1f -> 1f
                else -> value
            }

        fun normalizeSampleRateOrNull(hz: Int): Int? =
            if (hz in MIN_SAMPLE_RATE_HZ..MAX_SAMPLE_RATE_HZ) hz else null

        private fun normalizeSampleRate(hz: Int): Int =
            normalizeSampleRateOrNull(hz) ?: DEFAULT_SAMPLE_RATE_HZ
    }
}
