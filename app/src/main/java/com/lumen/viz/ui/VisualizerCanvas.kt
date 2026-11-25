package com.lumen.viz.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import com.lumen.viz.audio.Frame
import com.lumen.viz.model.VizMode
import com.lumen.viz.model.VizTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun VisualizerCanvas(frame: Frame, mode: VizMode, theme: VizTheme, modifier: Modifier) {
    Canvas(modifier) {
        when (mode) {
            VizMode.BARS -> drawBars(frame.bars, theme)
            VizMode.ORBIT -> drawOrbit(frame.bars, theme)
            VizMode.PULSE -> drawPulse(frame.intensity, theme)
            VizMode.WAVE -> {
                val right = frame.rightWave
                if (right == null) {
                    drawWave(frame.wave, theme.glow, 0.5f, 1f, frame.intensity)
                } else {
                    drawWave(frame.wave, theme.stops.first(), 0.25f, 0.5f, frame.intensity)
                    drawWave(right, theme.stops.last(), 0.75f, 0.5f, frame.intensity)
                }
            }
            VizMode.MIRROR -> drawMirror(frame.bars, theme)
            VizMode.DOTS -> drawDots(frame.bars, theme)
            VizMode.RIBBON -> drawStereoRibbon(frame, theme)
            VizMode.PRISM -> drawPrism(frame, theme)
            VizMode.REFLECTIONS -> Unit
        }
    }
}

private fun gradient(t: Float, stops: List<Color>): Color {
    val x = t.coerceIn(0f, 1f)
    return if (x < 0.5f) lerp(stops[0], stops[1], x * 2f) else lerp(stops[1], stops[2], (x - 0.5f) * 2f)
}

private fun DrawScope.drawBars(bars: FloatArray, theme: VizTheme) {
    val n = bars.size
    if (n == 0) return
    val slot = size.width / n
    for (i in 0 until n) {
        val level = bars[i].coerceIn(0f, 1f)
        val barW = slot * (0.45f + level * 0.35f)
        val h = (0.014f + level * 0.986f) * size.height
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
    wave: FloatArray, color: Color, center: Float, span: Float, intensity: Float,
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
        path, color,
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
        val lit = (level * rows).roundToInt()
        val r = min(cw, rh) * (0.24f + level * 0.14f)
        val color = gradient(c.toFloat() / (cols - 1).coerceAtLeast(1), theme.stops)
        for (row in 0 until rows) {
            drawCircle(
                color = if (row < lit) color else color.copy(alpha = 0.08f),
                radius = r,
                center = Offset(c * cw + cw / 2f, size.height - (row + 0.5f) * rh),
            )
        }
    }
}


private fun DrawScope.drawStereoRibbon(frame: Frame, theme: VizTheme) {
    val right = frame.rightWave
    if (right == null) {
        drawRibbon(frame.wave, 0.5f, frame.intensity, theme.glow)
    } else {
        drawRibbon(frame.wave, 0.39f, frame.intensity, theme.stops.first())
        drawRibbon(right, 0.61f, frame.intensity, theme.stops.last())
    }
}

private fun DrawScope.drawRibbon(wave: FloatArray, baseline: Float, intensity: Float, color: Color) {
    if (wave.size < 2) return
    val extent = min(size.width, size.height)
    val centers = List(wave.size) { i ->
        val x = i.toFloat() / wave.lastIndex * size.width
        val sample = (wave[(i - 1).coerceAtLeast(0)] + wave[i] * 2f +
            wave[(i + 1).coerceAtMost(wave.lastIndex)]) * 0.25f
        Offset(x, size.height * baseline + (0.5f - sample) * extent * intensity * 0.48f)
    }
    val thickness = extent * (0.002f + intensity * 0.027f)
    for (layer in 3 downTo 1) {
        val spread = thickness * layer
        val upper = centers.mapIndexed { i, center ->
            center.copy(y = center.y - spread * (0.5f + wave[i]))
        }
        val lower = centers.mapIndexed { i, center ->
            center.copy(y = center.y + spread * (1.5f - wave[i]))
        }
        val ribbon = Path().apply {
            moveTo(upper.first().x, upper.first().y)
            traceRibbon(upper)
            lineTo(lower.last().x, lower.last().y)
            traceRibbon(lower.asReversed())
            close()
        }
        drawPath(ribbon, color.copy(alpha = 0.34f / layer))
    }
    val trace = Path().apply {
        moveTo(centers.first().x, centers.first().y)
        traceRibbon(centers)
    }
    drawPath(trace, lerp(color, Color.White, 0.38f),
        style = Stroke(width = extent * (0.002f + 0.002f * intensity), cap = StrokeCap.Round))
}

private fun Path.traceRibbon(points: List<Offset>) {
    for (i in 1 until points.lastIndex) {
        val point = points[i]
        val next = points[i + 1]
        quadraticBezierTo(point.x, point.y, (point.x + next.x) * 0.5f, (point.y + next.y) * 0.5f)
    }
    lineTo(points.last().x, points.last().y)
}

private fun DrawScope.drawPrism(frame: Frame, theme: VizTheme) {
    val bands = frame.bars
    if (bands.size < 3) return
    val split = bands.size / 3
    val bass = bands.take(split).maxOrNull() ?: 0f
    val mids = bands.drop(split).take(split).maxOrNull() ?: 0f
    val treble = bands.drop(split * 2).maxOrNull() ?: 0f
    val center = Offset(size.width * 0.5f, size.height * 0.5f)
    val extent = min(size.width, size.height)
    val length = extent * (0.24f + 0.13f * frame.intensity + 0.09f * bass)
    val hub = center + Offset(length * (0.12f - mids * 0.22f), length * 0.16f)
    val facets = 12
    val outer = List(facets) { i ->
        val angle = -PI.toFloat() * 0.5f + i * 2f * PI.toFloat() / facets
        val radius = length * (if (i % 3 == 0) 1f else 0.54f + mids * 0.20f)
        center + Offset(cos(angle) * radius, sin(angle) * radius)
    }
    val inner = outer.mapIndexed { i, point ->
        hub + (point - hub) * (if (i % 2 == 0) 0.51f else 0.68f)
    }
    for (i in outer.indices) {
        val next = (i + 1) % facets
        val accent = gradient(i.toFloat() / outer.lastIndex, theme.stops)
        drawFacet(hub, inner[i], inner[next], lerp(accent, theme.glow, 0.45f).copy(alpha = 0.28f + mids * 0.35f))
        drawFacet(inner[i], outer[i], outer[next], accent.copy(alpha = 0.38f + frame.intensity * 0.25f))
        drawFacet(inner[i], outer[next], inner[next], lerp(accent, Color.White, 0.20f).copy(alpha = 0.52f))
        val highlight = lerp(accent, Color.White, 0.25f + treble * 0.50f)
        drawLine(highlight.copy(alpha = 0.13f + treble * 0.17f), outer[i], outer[next],
            strokeWidth = extent * (0.008f + treble * 0.018f))
        drawLine(highlight, outer[i], outer[next], strokeWidth = extent * (0.002f + treble * 0.003f))
        drawLine(highlight.copy(alpha = 0.38f + treble * 0.42f), inner[i], outer[next],
            strokeWidth = extent * 0.002f)
    }
}

private fun DrawScope.drawFacet(a: Offset, b: Offset, c: Offset, color: Color) {
    val path = Path().apply {
        moveTo(a.x, a.y)
        lineTo(b.x, b.y)
        lineTo(c.x, c.y)
        close()
    }
    drawPath(path, color)
}
