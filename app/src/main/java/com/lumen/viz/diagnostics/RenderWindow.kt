package com.lumen.viz.diagnostics

/** Owned by one draw thread. Counts completed draw calls, not GPU presentation. */
internal class RenderWindow(private val backend: String) {
    private var since = 0L
    private var previous = 0L
    private var tag = ""
    private var frames = 0
    private var slow = 0
    private var longest = 0L

    // One outstanding snapshot per renderer, no frame-time SDK calls or map allocations.
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val pending = java.util.concurrent.atomic.AtomicBoolean()
    private var reportTag = ""
    private var reportFrames = 0
    private var reportSlow = 0
    private var reportLongest = 0L
    private var reportDuration = 0L
    private val publish = Runnable {
        try {
            LumenCapture.event("render_health", mapOf(
                "preset" to reportTag, "backend" to backend, "draws" to reportFrames,
                "draw_hz" to (reportFrames * 1_000_000_000L / reportDuration).toInt(),
                "slow_frames" to reportSlow, "max_gap_ms" to (reportLongest / 1_000_000L).toInt()
            ), warning = reportSlow > 5)
        } finally {
            pending.set(false)
        }
    }

    fun drawn(preset: String) {
        val now = System.nanoTime()
        PresetMetrics.draw(backend, preset, now)
        val gap = now - previous
        previous = now
        if (tag != preset || since == 0L || gap > 2_000_000_000L) {
            tag = preset
            reset(now)
            return
        }
        frames++
        if (gap > 50_000_000L) slow++
        longest = maxOf(longest, gap)
        val duration = now - since
        if (duration < 5_000_000_000L) return
        if (pending.compareAndSet(false, true)) {
            reportTag = preset
            reportFrames = frames
            reportSlow = slow
            reportLongest = longest
            reportDuration = duration
            if (!main.post(publish)) pending.set(false)
        }
        reset(now)
    }

    private fun reset(now: Long) {
        since = now
        frames = 0
        slow = 0
        longest = 0L
    }
}
