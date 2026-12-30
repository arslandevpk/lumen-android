package com.lumen.viz.ui

import com.lumen.viz.audio.MilkdropAudio
import org.junit.Assert.*
import org.junit.Test

class MilkSampleCursorTest {
    private val cursor = MilkSampleCursor()
    private val data = FloatArray(1024) { it.toFloat() }
    private fun frame(id: Long, src: String = "MIC") =
        MilkdropAudio(data, null, 48000f, sourceName = src, sampleEndId = id)

    @Test fun freshTailUsesIdsRegardlessOfRenderDelay() {
        assertEquals(400, cursor.take(frame(2000), 1L)!!.size)
        assertNull(cursor.take(frame(2000), 20000000L))
        assertArrayEquals(floatArrayOf(1022f, 1023f), cursor.take(frame(2002), 90000000L), 0f)
        assertArrayEquals(data, cursor.take(frame(9000), 90000001L), 0f)
    }

    @Test fun streamChangesAndSurfaceReset() {
        cursor.take(frame(6000), 1L)
        assertEquals(400, cursor.take(frame(6001, "INTERNAL"), 2L)!!.size)
        assertEquals(20, cursor.take(frame(20, "INTERNAL"), 3L)!!.size)
        assertEquals(400, cursor.take(frame(7000, "FILE"), 4L)!!.size)
        assertEquals(367, cursor.take(frame(7001, "FILE").copy(sampleRate = 44100f), 5L)!!.size)
        cursor.reset()
        assertEquals(400, cursor.take(frame(7001, "FILE"), 6L)!!.size)
    }

    @Test fun stereoTailIsInterleavedOnce() {
        cursor.take(frame(1000), 1L)
        val a = frame(1002).copy(right = floatArrayOf(-1f, -2f))
        assertArrayEquals(floatArrayOf(1022f, -1f, 1023f, -2f), cursor.take(a, 2L), 0f)
        assertNull(cursor.take(a.copy(), 3L))
    }

    @Test fun syntheticClockAndEmptyInput() {
        val a = frame(0, "DEMO")
        assertNull(cursor.take(a.copy(left = floatArrayOf()), 1L))
        assertEquals(400, cursor.take(a, 1L)!!.size)
        assertEquals(480, cursor.take(a, 10000001L)!!.size)
    }
}
