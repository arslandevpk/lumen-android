package com.lumen.viz.ui

import com.lumen.viz.audio.MilkdropAudio
import com.lumen.viz.audio.SnapshotClock

/** One cursor per GL renderer. IDs count PCM frames, not interleaved floats. */
internal class MilkSampleCursor {
    private val clock = SnapshotClock()
    private var source = ""
    private var rate = 0f
    private var end = 0L
    var clampedDeltas = 0L
        private set
    var duplicates = 0L
        private set

    fun reset() {
        clock.reset()
        source = ""
        rate = 0f
        end = 0L
    }

    fun take(audio: MilkdropAudio, now: Long): FloatArray? {
        val left = audio.left
        val right = audio.right
        val available = minOf(left.size, right?.size ?: left.size)
        if (available == 0 || !audio.sampleRate.isFinite() || audio.sampleRate <= 0f) return null
        val next = audio.sampleEndId
        if (source != audio.sourceName || rate != audio.sampleRate || next < end) {
            reset()
            source = audio.sourceName
            rate = audio.sampleRate
        }
        val count = when {
            next <= 0L -> clock.count(now, rate.toInt(), available)
            next == end -> { duplicates++; return null }
            end == 0L -> minOf(available, (rate / 120f).toInt().coerceAtLeast(1), next.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            else -> minOf(next - end, available.toLong()).toInt()
        }
        if (end > 0 && next - end > available) clampedDeltas++
        end = next
        if (count == 0) return null
        val start = left.size - count
        if (right == null) return left.copyOfRange(start, left.size)
        val rightStart = right.size - count
        return FloatArray(count * 2) { i ->
            if (i % 2 == 0) left[start + i / 2] else right[rightStart + i / 2]
        }
    }
}
