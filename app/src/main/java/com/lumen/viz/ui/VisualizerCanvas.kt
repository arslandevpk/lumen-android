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
            VizMode.PULSE -> drawPulse(frame.bars, theme)
            VizMode.WAVE -> {
                val right = frame.rightWave
                if (right == null) {
                    drawWave(frame.wave, theme.glow, 0.5f, 1f)
                } else {
                    drawWave(frame.wave, theme.stops.first(), 0.25f, 0.5f)
                    drawWave(right, theme.stops.last(), 0.75f, 0.5f)
                }
            }
            VizMode.MIRROR -> drawMirror(frame.bars, theme)
            VizMode.DOTS -> drawDots(frame.bars, theme)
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

private fun DrawScope.drawPulse(bars: FloatArray, theme: VizTheme) {
    val avg = if (bars.isEmpty()) 0f else bars.average().toFloat()
    val c = Offset(size.width / 2f, size.height / 2f)
    val base = min(size.width, size.height) * 0.06f
    for (k in 0 until 6) {
        val r = base * (1f + k * 0.6f) * (1f + avg * 1.2f)
        val alpha = ((1f - k / 6f) * (0.3f + avg * 0.7f)).coerceIn(0f, 1f)
        drawCircle(
            color = gradient(k / 6f, theme.stops).copy(alpha = alpha),
            radius = r, center = c, style = Stroke(width = 8f)
        )
    }
    drawCircle(theme.glow, radius = base * (1f + avg), center = c)
}

private fun DrawScope.drawWave(wave: FloatArray, color: Color, center: Float, span: Float) {
    if (wave.size < 2) return
    val path = Path()
    for (i in wave.indices) {
        val x = i.toFloat() / (wave.size - 1) * size.width
        val y = (center + (0.5f - wave[i].coerceIn(0f, 1f)) * span) * size.height
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(
        path, color,
        style = Stroke(width = 5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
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
