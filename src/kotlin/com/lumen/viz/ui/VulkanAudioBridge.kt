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
)

/**
 * Thread-safe, bounded ring-buffer bridge from an arbitrary audio producer
 * thread to the single Vulkan rendering thread.
 *
 * Design decisions:
 * - Does NOT perform FFT, windowing, band extraction, or beat detection. All
 *   analysis remains in native `AudioDSPProcessor` (1024-point Hann FFT, hop 512,
 *   128 spectrum bins, 48 bands).
 * - Overflow policy: **drop-oldest** to preserve minimum visual latency for
 *   live audio. Dropped sample counts are tracked for diagnostics.
 * - Underflow policy: emits a bounded zero-filled silence slice so the native
 *   DSP decays smoothly rather than resetting on empty input.
 * - Reset policy: [requestReset] schedules a single empty-PCM frame so the
 *   native DSP intentionally resets its analysis state.
 * - Sample-rate changes: clears queued samples from the previous rate so mixed
 *   sample rates are never fed together into the native DSP.
 * - Zero external Android dependencies so this class can be unit-tested on JVM.
 */
class VulkanAudioBridge(
    val capacitySamples: Int = DEFAULT_CAPACITY_SAMPLES,
    val maxFrameSamples: Int = DEFAULT_MAX_FRAME_SAMPLES,
    val silenceFrameSamples: Int = DEFAULT_SILENCE_FRAME_SAMPLES,
    initialSampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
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

    // Render-thread-only reusable arrays to avoid steady-state GC churn.
    private val silenceScratch = FloatArray(
        silenceFrameSamples.also {
            require(it > 0) { "silenceFrameSamples must be > 0, got $it" }
        },
    )
    private var cachedOutArray = FloatArray(0)

    init {
        require(maxFrameSamples > 0) { "maxFrameSamples must be > 0, got $maxFrameSamples" }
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
                // Drop stale samples from the previous sample rate so the native
                // DSP never analyzes a concatenated mixed-rate buffer.
                clearBufferLocked()
                this.sampleRateHz = validRate
            }

            // If incoming chunk exceeds total capacity, keep only the newest
            // capacitySamples entries (drop-oldest policy).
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
            resetPending = true
        }
    }

    override fun clear() {
        synchronized(lock) {
            clearBufferLocked()
        }
    }

    fun pause() {
        synchronized(lock) {
            paused = true
            clearBufferLocked()
        }
    }

    fun resume() {
        synchronized(lock) {
            paused = false
        }
    }

    /**
     * Drains up to [maxFrameSamples] fresh mono PCM samples for the current
     * render frame. Must be called only from the single rendering thread.
     *
     * Behavior:
     * - If [requestReset] was called, returns an empty PCM array once with
     *   `isReset = true` so the native DSP resets cleanly.
     * - If fresh samples are available, returns them exactly once.
     * - If the buffer is temporarily empty, returns a reusable zero-filled
     *   silence array with `isSilenceFallback = true` so native DSP decays
     *   smoothly instead of resetting on temporary audio starvation.
     */
    fun consumeForFrame(): VulkanAudioFrame {
        synchronized(lock) {
            val rate = sampleRateHz
            val currentInt = intensity
            val dropped = droppedSamplesPending
            droppedSamplesPending = 0L

            if (resetPending) {
                resetPending = false
                return VulkanAudioFrame(
                    pcm = EMPTY_PCM,
                    sampleRateHz = rate,
                    intensity = currentInt,
                    isSilenceFallback = false,
                    isReset = true,
                    droppedSamplesSinceLastFrame = dropped,
                )
            }

            if (paused || bufferedCount == 0) {
                silenceUnderflowFrames++
                return VulkanAudioFrame(
                    pcm = silenceScratch,
                    sampleRateHz = rate,
                    intensity = currentInt,
                    isSilenceFallback = true,
                    isReset = false,
                    droppedSamplesSinceLastFrame = dropped,
                )
            }

            val count = bufferedCount.coerceAtMost(maxFrameSamples)
            val out = if (cachedOutArray.size == count) {
                cachedOutArray
            } else {
                FloatArray(count).also { cachedOutArray = it }
            }

            for (i in 0 until count) {
                out[i] = ring[readIndex]
                readIndex = (readIndex + 1) % capacitySamples
            }
            bufferedCount -= count

            return VulkanAudioFrame(
                pcm = out,
                sampleRateHz = rate,
                intensity = currentInt,
                isSilenceFallback = false,
                isReset = false,
                droppedSamplesSinceLastFrame = dropped,
            )
        }
    }

    private fun clearBufferLocked() {
        readIndex = 0
        writeIndex = 0
        bufferedCount = 0
    }

    companion object {
        const val MIN_SAMPLE_RATE_HZ = 8_000
        const val MAX_SAMPLE_RATE_HZ = 384_000
        const val DEFAULT_SAMPLE_RATE_HZ = 48_000
        const val DEFAULT_CAPACITY_SAMPLES = 16_384 // ~341 ms at 48 kHz
        const val DEFAULT_MAX_FRAME_SAMPLES = 2_048 // ~42.6 ms at 48 kHz
        const val DEFAULT_SILENCE_FRAME_SAMPLES = 512 // 1 native FFT hop (~10.7 ms at 48 kHz)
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
