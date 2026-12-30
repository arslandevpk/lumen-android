package com.lumen.viz.ui

import com.lumen.viz.diagnostics.LumenCapture
import android.os.Handler
import android.os.Looper
import com.lumen.viz.diagnostics.DiagnosticsSession

/** Render-thread counters. No audio buffers, raw frequency bins or exception text leave the device. */
internal class VulkanHealth {
    private val main = Handler(Looper.getMainLooper())
    private val gpu = FloatArray(5)
    private var start = 0L
    private var lastFrame = 0
    private var real = 0
    private var padding = 0
    private var dropped = 0L
    private var frames = 0
    private var pulse = 0f
    private var intensity = 0f
    private var spectrum = 0f

    fun reset() {
        start = 0L
        lastFrame = 0
        clearWindow()
    }

    private fun clearWindow() {
        real = 0
        padding = 0
        dropped = 0
        frames = 0
        pulse = 0f
        intensity = 0f
        spectrum = 0f
    }

    fun frame(preset: VulkanPreset, handle: Long, time: Long, audio: VulkanAudioFrame) {
        if (start == 0L) start = time
        frames++
        real += audio.realSampleCount
        padding += audio.silenceSampleCount
        dropped += audio.droppedSamplesSinceLastFrame
        VulkanNative.readMetrics(handle, gpu)
        val submitted = gpu[0].toInt()
        if (lastFrame != submitted) {
            pulse = maxOf(pulse, gpu[2])
            intensity = maxOf(intensity, gpu[3])
            spectrum = maxOf(spectrum, gpu[4])
        }
        if (time - start < 5_000_000_000L) return
        val w_real = real
        val w_padding = padding
        val w_dropped = dropped
        val w_frames = frames
        val w_spectrum = spectrum
        val w_pulse = pulse
        val w_intensity = intensity
        val w_start = start
        val w_lastFrame = lastFrame
        val w_rate = audio.sampleRateHz
        val w_gain = gpu[1]
        main.post {
            val status = when {
                submitted == w_lastFrame -> "no_submissions"
                w_real == 0 -> "no_pcm"
                w_dropped > 0 -> "overflow"
                w_padding > w_real -> "underflow"
                w_spectrum < .01f -> "low_signal"
                else -> "active"
            }
            report("vulkan_audio_health", preset, status, mapOf(
                "window_ms" to ((time-w_start)/1_000_000).toInt(),
                "sample_rate" to w_rate, "real_samples" to w_real,
                "padded_samples" to w_padding, "dropped_samples" to w_dropped.toInt(),
                "render_calls" to w_frames, "gpu_submits" to submitted-w_lastFrame,
                "gain_x100" to (w_gain*100).toInt(), "beat_pct" to (w_pulse*100).toInt(),
                "intensity_pct" to (w_intensity*100).toInt(), "spectrum_pct" to (w_spectrum*100).toInt()
            ))
        }
        start = time
        lastFrame = submitted
        clearWindow()
    }

    fun failure(preset: VulkanPreset, code: VulkanErrorCode) =
        report("vulkan_render_error", preset, code.name, emptyMap())

    private fun report(event: String, preset: VulkanPreset, status: String, counts: Map<String, Int>) {
        main.post {
            val fields = mutableMapOf<String, Any>("preset" to preset.nativeId, "status" to status)
            fields.putAll(counts)
            LumenCapture.event(event, fields,
                warning = status != "active", failure = event == "vulkan_render_error")
            runCatching { DiagnosticsSession.event(event, fields.mapValues { it.value.toString() }) }
        }
    }
}
