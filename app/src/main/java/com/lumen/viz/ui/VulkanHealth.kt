package com.lumen.viz.ui

import com.lumen.viz.diagnostics.LumenCapture
import android.os.Handler
import android.os.Looper
import com.lumen.viz.diagnostics.DiagnosticsSession
import com.posthog.PostHog
import sh.measure.android.Measure
import sh.measure.android.attributes.AttributeValue
import sh.measure.android.attributes.IntAttr
import sh.measure.android.attributes.StringAttr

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
        val status = when {
            submitted == lastFrame -> "no_submissions"
            real == 0 -> "no_pcm"
            dropped > 0 -> "overflow"
            padding > real -> "underflow"
            spectrum < .01f -> "low_signal"
            else -> "active"
        }
        report("vulkan_audio_health", preset, status, mapOf(
            "window_ms" to ((time-start)/1_000_000).toInt(),
            "sample_rate" to audio.sampleRateHz, "real_samples" to real,
            "padded_samples" to padding, "dropped_samples" to dropped.toInt(),
            "render_calls" to frames, "gpu_submits" to submitted-lastFrame,
            "gain_x100" to (gpu[1]*100).toInt(), "beat_pct" to (pulse*100).toInt(),
            "intensity_pct" to (intensity*100).toInt(), "spectrum_pct" to (spectrum*100).toInt()
        ))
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
            LumenCapture.event(event, fields.mapValues { it.value.toString() },
                warning = status != "active", failure = event == "vulkan_render_error")
            runCatching { DiagnosticsSession.event(event, fields.mapValues { it.value.toString() }) }
            runCatching { PostHog.capture(event, properties = fields) }
            runCatching {
                val attrs = mutableMapOf<String, AttributeValue>(
                    "preset" to StringAttr(preset.nativeId), "status" to StringAttr(status))
                counts.forEach { (key, value) -> attrs[key] = IntAttr(value) }
                Measure.trackEvent(event, attrs)
            }
        }
    }
}
