package com.lumen.viz.diagnostics

/** One active visualization in Lumen. The draw path only updates primitive counters. */
internal class PresetMetrics(
    val preset: String, val category: String, val source: String,
    private val backend: String, private val drawKey: String,
) {
    companion object {
        @Volatile var current: PresetMetrics? = null
        fun draw(backend: String, key: String, now: Long) {
            val target = current ?: return
            if (backend == target.backend && key == target.drawKey) target.drawTime(now)
        }
    }

    private var first = 0L
    private var last = 0L
    private var draws = 0L
    private var slow = 0L
    private var ticks = 0L
    private var samples = 0L
    private var ageMs = 0.0
    private var intensity = 0.0
    private var lastEnd = -1L
    private var repeats = 0L
    private var gain = 0f
    private var rate = 0
    private var fft = 0

    @Synchronized private fun drawTime(now: Long) {
        if (draws == 0L) first = now else if (now - last > 50_000_000L) slow++
        last = now
        draws++
    }

    // Main thread only. Repeated analysis windows are not duplicate native submissions.
    fun analysis(now: Long, captured: Long, end: Long, hz: Int, size: Int, sensitivity: Float, signal: Float) {
        ticks++
        gain = sensitivity
        rate = hz
        fft = size
        intensity += if (signal.isFinite()) signal.toDouble() else 0.0
        if (captured in 1..now) {
            ageMs += (now - captured) / 1e6
            samples++
            if (end == lastEnd) repeats++
            lastEnd = end
        }
    }

    @Synchronized fun snapshot(): Map<String, String> = mapOf(
        "preset" to preset, "engine" to category, "source" to source, "backend" to backend,
        "draw_calls" to draws.toString(), "draw_gaps_over_50ms" to slow.toString(),
        "avg_fps" to if (last > first) ((draws - 1) * 1e9 / (last - first)).toString() else "unavailable",
        "analysis_ticks" to ticks.toString(), "pcm_observations" to samples.toString(),
        "repeated_sample_windows" to repeats.toString(), "sample_rate" to rate.toString(),
        "analysis_fft" to fft.toString(), "sensitivity" to gain.toString(),
        "avg_sample_age_ms" to if (samples > 0) (ageMs / samples).toString() else "unavailable",
        "avg_intensity" to if (ticks > 0) (intensity / ticks).toString() else "unavailable",
    )

    fun drain(): Map<String, String>? = synchronized(this) {
        if (ticks == 0L && draws == 0L) return null
        val values = snapshot()
        first = 0; last = 0; draws = 0; slow = 0
        ticks = 0; samples = 0; repeats = 0; lastEnd = -1
        ageMs = 0.0; intensity = 0.0
        values
    }
}
