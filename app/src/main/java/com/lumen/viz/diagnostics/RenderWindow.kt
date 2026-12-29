package com.lumen.viz.diagnostics

/** Owned by one draw thread. Counts completed draw calls, not GPU presentation. */
internal class RenderWindow(private val backend: String) {
    private var since = 0L
    private var previous = 0L
    private var tag = ""
    private var frames = 0
    private var slow = 0
    private var longest = 0L

    fun drawn(preset: String) {
        val now = System.nanoTime()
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
        LumenCapture.event("render_health", mapOf(
            "preset" to preset, "backend" to backend, "draws" to frames,
            "draw_hz" to (frames * 1_000_000_000L / duration).toInt(),
            "slow_frames" to slow, "max_gap_ms" to (longest / 1_000_000L).toInt()
        ), warning = slow > 5)
        reset(now)
    }

    private fun reset(now: Long) {
        since = now
        frames = 0
        slow = 0
        longest = 0L
    }
}
