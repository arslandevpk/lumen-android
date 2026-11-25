package com.lumen.viz.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * HSV colour wheel: angle = hue, radius = saturation.
 * Drag to pick (colour applies live). A tap closes the wheel and keeps the colour already picked.
 */
@Composable
fun ColorWheel(color: Color, onPick: (Color) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val pickColor by rememberUpdatedState(onPick)
    val closeWheel by rememberUpdatedState(onClose)
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(color.toArgb(), hsv)
    val hueColors = remember {
        List(13) { Color(android.graphics.Color.HSVToColor(floatArrayOf(it * 30f, 1f, 1f))) }
    }
    Canvas(
        modifier
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { pickColor(pickAt(it, size.width.toFloat(), size.height.toFloat())) },
                    onDrag = { change, _ ->
                        pickColor(pickAt(change.position, size.width.toFloat(), size.height.toFloat()))
                    },
                )
            }
            .pointerInput(Unit) {
                detectTapGestures(onTap = { closeWheel() })
            }
    ) {
        val c = Offset(size.width / 2f, size.height / 2f)
        val r = min(size.width, size.height) / 2f
        drawCircle(brush = Brush.sweepGradient(hueColors, c), radius = r, center = c)
        drawCircle(
            brush = Brush.radialGradient(listOf(Color.White, Color.Transparent), c, r),
            radius = r, center = c,
        )
        val a = Math.toRadians(hsv[0].toDouble())
        val d = hsv[1] * r
        val m = Offset(c.x + cos(a).toFloat() * d, c.y + sin(a).toFloat() * d)
        drawCircle(color = Color.White, radius = 9f, center = m, style = Stroke(width = 3f))
    }
}

private fun pickAt(p: Offset, w: Float, h: Float): Color {
    val cx = w / 2f
    val cy = h / 2f
    val dx = p.x - cx
    val dy = p.y - cy
    val r = min(cx, cy)
    var deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
    if (deg < 0f) deg += 360f
    val s = (hypot(dx, dy) / r).coerceIn(0f, 1f)
    return Color(android.graphics.Color.HSVToColor(floatArrayOf(deg, s, 1f)))
}
