package com.lumen.viz.diagnostics

import org.junit.Assert.*
import org.junit.Test

class PresetMetricsTest {
    @Test fun allRoutesAndRenderers() {
        val routes = mapOf("Lumen" to "canvas", "Lumen 3D" to "opengl",
            "Milk" to "projectm", "Imported" to "projectm", "Vulkan" to "vulkan")
        try {
            for ((category, backend) in routes) for (source in listOf("MIC", "INTERNAL", "FILE")) {
                val tag = if (category == "Imported") "IMPORTED_MILK" else "preset"
                val m = PresetMetrics(tag, category, source, backend, "draw")
                PresetMetrics.current = m
                PresetMetrics.draw("wrong", "draw", 1)
                PresetMetrics.draw(backend, "previous", 2)
                PresetMetrics.draw(backend, "draw", 10_000_000)
                PresetMetrics.draw(backend, "draw", 110_000_000)
                repeat(2) { m.analysis(20_000_000, 15_000_000, 1024, 48000, 1024, 1f, .5f) }
                val values = m.snapshot()
                assertEquals(source, values["source"])
                assertEquals(category, values["engine"])
                assertEquals(tag, values["preset"])
                assertEquals("2", values["draw_calls"])
                assertEquals("1", values["draw_gaps_over_50ms"])
                assertEquals("10.0", values["avg_fps"])
                assertEquals("5.0", values["avg_sample_age_ms"])
                assertEquals("1", values["repeated_sample_windows"])
                assertEquals("0.5", values["avg_intensity"])
                assertEquals(values, m.drain())
                assertNull(m.drain())
            }
        } finally { PresetMetrics.current = null }
    }

    @Test fun absentPcmAndNoDraws() {
        val m = PresetMetrics("preset", "Lumen", "MIC", "canvas", "draw")
        m.analysis(100, 0, 0, 0, 0, 1f, Float.NaN)
        val values = m.snapshot()
        assertEquals("unavailable", values["avg_sample_age_ms"])
        assertEquals("unavailable", values["avg_fps"])
        assertEquals("0", values["pcm_observations"])
        assertEquals("0.0", values["avg_intensity"])
    }
}
