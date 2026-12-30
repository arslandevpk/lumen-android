package com.lumen.viz.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import com.lumen.viz.audio.Frame
import com.lumen.viz.diagnostics.DiagnosticsSession
import com.lumen.viz.model.VizMode
import com.lumen.viz.model.VizTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import java.util.concurrent.atomic.AtomicLong

private val canvasFrameCount = AtomicLong()

@Composable
fun VisualizerCanvas(frame: Frame, mode: VizMode, theme: VizTheme, modifier: Modifier) {
    val health = androidx.compose.runtime.remember(mode) { com.lumen.viz.diagnostics.RenderWindow("canvas") }
    Canvas(modifier) {
        val diagnosticsActive = DiagnosticsSession.isActive()
        val startedAtNs = if (diagnosticsActive) System.nanoTime() else 0L
        when (mode) {
            VizMode.BARS -> drawBars(frame.bars, theme)
            VizMode.ORBIT -> drawOrbit(frame.bars, theme)
            VizMode.PULSE -> drawPulse(frame.intensity, theme)
            VizMode.WAVE -> {
                val right = frame.rightWave
                if (right == null) {
                    drawWave(frame.wave, theme.glow, 0.5f, 1f, frame.intensity, theme.takeIf { it in com.lumen.viz.model.Themes.mixes }?.stops)
                } else {
                    drawWave(frame.wave, theme.stops.first(), 0.25f, 0.5f, frame.intensity)
                    drawWave(right, theme.stops.last(), 0.75f, 0.5f, frame.intensity)
                }
            }
            VizMode.MIRROR -> drawMirror(frame.bars, theme)
            VizMode.DOTS -> drawDots(frame.bars, theme)
            VizMode.RIBBON -> drawStereoRibbon(frame, theme)
            VizMode.PRISM -> drawPrism(frame, theme)
            VizMode.STARFIELD, VizMode.REFLECTIONS,
            VizMode.SLIPSTREAM, VizMode.ODYSSEY,
            VizMode.ELECTRIC_IRIS, VizMode.AUDIO_WEB, VizMode.CHROMATIC_DOTS,
            VizMode.STRANGE_ATTRACTOR, VizMode.POCKET_LED,
            VizMode.NEBULA_TUNNEL, VizMode.LIQUID_FERROFLUID,
            VizMode.SYNTHWAVE_HORIZON, VizMode.PARTICLE_OCEAN, VizMode.HYPERSPACE, VizMode.HYPER_K -> Unit
        }
        health.drawn(mode.name)
        if (diagnosticsActive) {
            val usesWaveform = mode == VizMode.WAVE || mode == VizMode.RIBBON
            val now = System.nanoTime()
            DiagnosticsSession.recordRendererInput(mapOf(
                "analysisFrameId" to frame.frameId.toString(),
                "sampleStartId" to frame.sampleStartId.toString(),
                "sampleEndId" to frame.sampleEndId.toString(),
                "inputFrameOrSampleRangeId" to
                    "${frame.frameId}:${frame.sampleStartId}-${frame.sampleEndId}",
                "captureSource" to frame.sourceName,
                "sourceImplementation" to frame.inputImplementation,
                "preset" to mode.name,
                "renderer" to "compose-canvas",
                "consumptionClass" to "FFT-derived data only",
                "directPcmSamplesReadByPreset" to "false",
                "fftDerivedValuesReadByPreset" to "true",
                "pcmDerivedFeatures" to if (usesWaveform) "processed waveform samples" else "none",
                "effectiveFftSize" to (frame.effectiveFftSize?.toString() ?: "unavailable"),
                "requestedFftSize" to frame.requestedFftSize.toString(),
                "appliedSensitivity" to frame.sensitivity.toString(),
                "channelFormat" to
                    "${frame.inputChannelCount}/${frame.inputChannelMask}/${frame.inputEncoding}",
                "pcmRawOrProcessed" to frame.pcmRawOrProcessed,
                "downmixed" to "false",
                "resampled" to "false",
                "waveformDecimated" to usesWaveform.toString(),
                "downmixedOrResampled" to if (usesWaveform) {
                    "waveform sampled to ${frame.wave.size} points; channels preserved when stereo"
                } else "no PCM sample input; FFT-derived features only",
                "fallback" to frame.inputFallback,
                "silenceSubstitution" to (frame.inputFallback == "zero-valued idle frame").toString(),
                "staleInputReuse" to (
                    frame.sampleCapturedAtNs > 0L && now - frame.sampleCapturedAtNs > 250_000_000L
                    ).toString(),
                "sampleAgeNs" to if (frame.sampleCapturedAtNs > 0L) {
                    (now - frame.sampleCapturedAtNs).toString()
                } else "unavailable",
            ))
            DiagnosticsSession.recordRender(
                frame.frameId, mode.name, "compose-canvas", startedAtNs,
                System.nanoTime() - startedAtNs, size.width.toInt(), size.height.toInt(),
                frame.intensity, canvasFrameCount.incrementAndGet(),
            )
        }
    }
}

private fun gradient(t: Float, stops: List<Color>): Color {
    val x = t.coerceIn(0f, 1f)
    return if (x < 0.5f) lerp(stops[0], stops[1], x * 2f) else lerp(stops[1], stops[2], (x - 0.5f) * 2f)
}

private fun spectrumHeight(level: Float): Float = 0.014f + level * 0.986f

private fun DrawScope.drawBars(bars: FloatArray, theme: VizTheme) {
    val n = bars.size
    if (n == 0) return
    val slot = size.width / n
    for (i in 0 until n) {
        val level = bars[i].coerceIn(0f, 1f)
        val barW = slot * (0.45f + level * 0.35f)
        val h = spectrumHeight(level) * size.height
        drawRect(
            color = gradient(i.toFloat() / (n - 1).coerceAtLeast(1), theme.stops),
            topLeft = Offset(i * slot + (slot - barW) / 2f, size.height - h),
            size = Size(barW, h)
        )
    }
}

private fun DrawScope.drawOrbit(bars: FloatArray, theme: VizTheme) {
    val n = bars.size
    if (n == 0) return
    val c = Offset(size.width / 2f, size.height / 2f)
    val base = min(size.width, size.height) * 0.2f
    for (i in 0 until n) {
        val a = (i.toFloat() / n) * 2f * PI.toFloat()
        val level = bars[i].coerceIn(0f, 1f)
        val r = base * (1f + level * 1.3f)
        val p1 = Offset(c.x + cos(a) * base, c.y + sin(a) * base)
        val p2 = Offset(c.x + cos(a) * r, c.y + sin(a) * r)
        drawLine(
            color = gradient(i.toFloat() / (n - 1).coerceAtLeast(1), theme.stops),
            start = p1, end = p2, strokeWidth = base * (0.025f + level * 0.025f), cap = StrokeCap.Round
        )
    }
    drawCircle(theme.glow.copy(alpha = 0.5f), radius = base * 0.6f, center = c)
}

private fun DrawScope.drawPulse(intensity: Float, theme: VizTheme) {
    val c = Offset(size.width / 2f, size.height / 2f)
    val extent = min(size.width, size.height)
    val outerRadius = extent * (0.15f + intensity * 0.31f)
    val lineWidth = extent * (0.008f + intensity * 0.012f)
    for (k in 0 until 6) {
        val position = k / 5f
        val radius = outerRadius * (0.25f + position * 0.75f)
        val alpha = (1f - position * 0.8f) * (0.3f + intensity * 0.7f)
        drawCircle(
            color = gradient(position, theme.stops).copy(alpha = alpha),
            radius = radius, center = c, style = Stroke(width = lineWidth),
        )
    }
    drawCircle(theme.glow, radius = outerRadius * 0.25f, center = c)
}

private fun DrawScope.drawWave(
    wave: FloatArray, color: Color, center: Float, span: Float, intensity: Float, stops: List<Color>? = null,
) {
    if (wave.size < 2) return
    val path = Path()
    for (i in wave.indices) {
        val x = i.toFloat() / (wave.size - 1) * size.width
        val y = (center + (0.5f - wave[i].coerceIn(0f, 1f)) * span * intensity) * size.height
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    val lineWidth = min(size.width, size.height) * (0.004f + intensity * 0.009f)
    drawPath(
        path, stops?.let { Brush.horizontalGradient(it) } ?: androidx.compose.ui.graphics.SolidColor(color),
        style = Stroke(width = lineWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

private fun DrawScope.drawMirror(bars: FloatArray, theme: VizTheme) {
    val n = bars.size
    if (n == 0) return
    val slot = size.width / n
    val mid = size.height / 2f
    for (i in 0 until n) {
        val level = bars[i].coerceIn(0f, 1f)
        val barW = slot * (0.45f + level * 0.35f)
        val h = (0.014f + level * 0.986f) * mid
        drawRect(
            color = gradient(i.toFloat() / (n - 1).coerceAtLeast(1), theme.stops),
            topLeft = Offset(i * slot + (slot - barW) / 2f, mid - h),
            size = Size(barW, h * 2f)
        )
    }
}

private fun DrawScope.drawDots(bars: FloatArray, theme: VizTheme) {
    val cols = bars.size
    if (cols == 0) return
    val rows = 16
    val cw = size.width / cols
    val rh = size.height / rows
    for (c in 0 until cols) {
        val level = bars[c].coerceIn(0f, 1f)
        val heightInRows = spectrumHeight(level) * rows
        val r = min(cw, rh) * (0.24f + level * 0.14f)
        val color = gradient(c.toFloat() / (cols - 1).coerceAtLeast(1), theme.stops)
        for (row in 0 until rows) {
            drawCircle(
                color = color.copy(alpha = color.alpha * (0.08f + 0.92f * (heightInRows - row).coerceIn(0f, 1f))),
                radius = r,
                center = Offset(c * cw + cw / 2f, size.height - (row + 0.5f) * rh),
            )
        }
    }
}


private fun DrawScope.drawStereoRibbon(frame: Frame, theme: VizTheme) {
    val referencePalette = theme.id == "seafoam"
    val leftColor = if (referencePalette) Color(0xFF00DFFF) else theme.stops.first()
    val rightColor = if (referencePalette) Color(0xFFCC32FF) else theme.stops.last()
    val right = frame.rightWave
    if (right == null) {
        drawRibbon(frame.wave, 0.5f, frame.intensity, leftColor)
    } else {
        drawRibbon(frame.wave, 0.36f, frame.intensity, leftColor)
        drawRibbon(right, 0.64f, frame.intensity, rightColor)
    }
}

private fun DrawScope.drawRibbon(wave: FloatArray, baseline: Float, intensity: Float, color: Color) {
    if (wave.size < 2) return
    val knots = min(16, wave.size)
    val extent = min(size.width, size.height)
    val centerY = size.height * baseline
    val energy = wave.maxOf { kotlin.math.abs(it - 0.5f) } * 2f
    val upper = ArrayList<Offset>(knots)
    val lower = ArrayList<Offset>(knots)
    val fold = ArrayList<Offset>(knots)
    for (i in 0 until knots) {
        val x = size.width * i / (knots - 1)
        val start = i * wave.size / knots
        val end = (i + 1) * wave.size / knots
        var mean = 0f
        var low = 0f
        var high = 0f
        for (j in start until end) {
            val sample = wave[j] - 0.5f
            mean += sample
            low = min(low, sample)
            high = maxOf(high, sample)
        }
        mean /= end - start
        val shape = extent * intensity
        val y = centerY - shape * mean * 0.8f
        val spread = extent * 0.002f + shape * energy * 0.026f
        upper += Offset(x, y - spread - shape * high * 0.33f)
        lower += Offset(x, y + spread - shape * low * 0.33f)
        val twist = 0.5f + (high + low).coerceIn(-0.5f, 0.5f) * 0.68f
        fold += Offset(x, upper.last().y + (lower.last().y - upper.last().y) * twist)
    }

    val top = ribbonSurface(upper, fold)
    val bottom = ribbonSurface(fold, lower)
    val viewport = extent * 0.20f
    val pale = lerp(color, Color.White, 0.58f)
    val alpha = 0.24f + energy * intensity * 0.76f
    drawPath(top, Brush.verticalGradient(
        listOf(color.copy(alpha = 0.83f * alpha), color.copy(alpha = 0.24f * alpha),
            Color.Transparent), startY = centerY - viewport, endY = centerY + viewport,
    ))
    drawPath(bottom, Brush.verticalGradient(
        listOf(Color.Transparent, color.copy(alpha = 0.24f * alpha),
            color.copy(alpha = 0.83f * alpha)), startY = centerY - viewport, endY = centerY + viewport,
    ))
    for (edge in listOf(upper, lower, fold)) {
        val path = Path().apply { moveTo(edge.first().x, edge.first().y); traceRibbon(edge) }
        drawPath(path, color.copy(alpha = 0.11f * alpha), style = Stroke(width = extent * 0.012f))
        drawPath(path, color.copy(alpha = 0.30f * alpha), style = Stroke(width = extent * 0.005f))
        drawPath(path, pale.copy(alpha = 0.82f * alpha), style = Stroke(width = extent * 0.0017f))
    }
}

private fun ribbonSurface(top: List<Offset>, bottom: List<Offset>): Path = Path().apply {
    moveTo(top.first().x, top.first().y)
    traceRibbon(top)
    lineTo(bottom.last().x, bottom.last().y)
    traceRibbon(bottom.asReversed())
    close()
}

private fun Path.traceRibbon(points: List<Offset>) {
    for (i in 1 until points.lastIndex) {
        val point = points[i]
        val next = points[i + 1]
        quadraticBezierTo(point.x, point.y, (point.x + next.x) * 0.5f, (point.y + next.y) * 0.5f)
    }
    lineTo(points.last().x, points.last().y)
}

private val prismPoints = listOf(
    Offset(0.09f, -0.47f), Offset(0.18f, -0.24f), Offset(0.47f, 0f),
    Offset(0.29f, 0.15f), Offset(0.18f, 0.22f), Offset(-0.04f, 0.45f),
    Offset(-0.13f, 0.25f), Offset(-0.47f, 0.04f), Offset(-0.23f, -0.20f),
    Offset(-0.11f, -0.19f), Offset(0.02f, -0.23f), Offset(0.20f, -0.12f),
    Offset(0.10f, 0.14f), Offset(-0.15f, 0.05f), Offset(0.29f, 0.01f),
)

private data class PrismFace(val a: Int, val b: Int, val c: Int, val tint: Int, val light: Float)

private val prismFaces = listOf(
    PrismFace(9, 0, 10, 0, 0.65f), PrismFace(0, 1, 11, 2, 0.83f),
    PrismFace(0, 11, 10, 1, 0.38f), PrismFace(8, 9, 13, 1, 0.30f),
    PrismFace(9, 10, 13, 0, 0.40f), PrismFace(10, 11, 13, 1, 0.95f),
    PrismFace(1, 2, 11, 3, 0.38f), PrismFace(2, 14, 11, 0, 0.64f),
    PrismFace(2, 3, 14, 1, 0.58f), PrismFace(3, 4, 14, 1, 0.82f),
    PrismFace(4, 12, 14, 1, 0.96f), PrismFace(14, 12, 11, 0, 0.32f),
    PrismFace(11, 12, 13, 1, 0.51f), PrismFace(8, 13, 7, 3, 0.62f),
    PrismFace(7, 13, 6, 2, 0.72f), PrismFace(6, 13, 5, 2, 0.55f),
    PrismFace(13, 12, 5, 3, 0.48f), PrismFace(12, 4, 5, 1, 0.55f),
)

private val prismHighlights = listOf(
    Triple(0, 11, 2), Triple(1, 2, 3), Triple(7, 8, 1), Triple(8, 13, 3),
    Triple(10, 13, 1), Triple(11, 13, 1), Triple(7, 6, 2), Triple(6, 5, 2),
    Triple(5, 12, 3), Triple(12, 14, 1), Triple(4, 14, 1), Triple(14, 2, 0),
)

private fun DrawScope.drawPrism(frame: Frame, theme: VizTheme) {
    val bands = frame.bars
    if (bands.size < 3) return
    val split = bands.size / 3
    val bass = bands.take(split).maxOrNull() ?: 0f
    val mids = bands.drop(split).take(split).maxOrNull() ?: 0f
    val treble = bands.drop(split * 2).maxOrNull() ?: 0f
    val center = Offset(size.width * 0.5f, size.height * 0.5f)
    val extent = min(size.width, size.height)
    val scale = extent * (0.69f + 0.17f * frame.intensity + 0.12f * bass)
    val palette = if (theme.id == "seafoam") {
        listOf(Color(0xFF2855FF), Color(0xFF05DFFF), Color(0xFFC638FF), Color(0xFFFFEF65))
    } else {
        listOf(theme.stops.last(), theme.stops[1], theme.glow, theme.stops.first())
    }
    val points = prismPoints.mapIndexed { i, point ->
        val flex = if (i >= 10) mids * if (i % 2 == 0) 0.052f else -0.052f else 0f
        center + Offset((point.x + flex) * scale, (point.y - flex * 0.6f) * scale * 1.12f)
    }
    for ((a, b, tint) in prismHighlights) {
        drawLine(palette[tint].copy(alpha = 0.14f + 0.18f * treble), points[a], points[b],
            strokeWidth = extent * (0.010f + 0.012f * treble), cap = StrokeCap.Round)
    }
    for (face in prismFaces) {
        val a = points[face.a]
        val b = points[face.b]
        val c = points[face.c]
        val tint = palette[face.tint]
        val bright = lerp(Color(0xFF040B24), tint, face.light * (0.65f + 0.35f * frame.intensity))
        val shadow = lerp(Color(0xFF02040F), tint, face.light * 0.19f)
        val path = Path().apply { moveTo(a.x, a.y); lineTo(b.x, b.y); lineTo(c.x, c.y); close() }
        drawPath(path, Brush.linearGradient(listOf(bright, shadow), start = b, end = (a + c) * 0.5f))
        drawPath(path, tint.copy(alpha = 0.18f), style = Stroke(width = extent * 0.0012f))
    }
    for ((a, b, tint) in prismHighlights) {
        val color = lerp(palette[tint], Color.White, 0.20f + treble * 0.36f)
        drawLine(color.copy(alpha = 0.69f + treble * 0.25f), points[a], points[b],
            strokeWidth = extent * (0.0017f + 0.0016f * treble), cap = StrokeCap.Round)
    }
}
