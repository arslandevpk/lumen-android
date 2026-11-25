package com.lumen.viz.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

internal const val LUMEN_INTRO_MS = 2600L

@Composable
internal fun LumenIntro(elapsedMs: Long, modifier: Modifier) {
    val particles = remember { introParticles() }
    Canvas(modifier.background(Color.Black)) {
        val time = elapsedMs / 1000f
        val gather = smoothstep(time / 0.86f)
        val scatter = smoothstep((time - 1.48f) / 1.12f)
        val opacity = smoothstep(time / 0.25f) * (1f - smoothstep((time - 1.92f) / 0.68f))
        val unit = min(size.width, size.height) * 0.58f
        for (particle in particles) {
            drawIntroParticle(particle, time, gather, scatter, opacity, unit)
        }
    }
}

private data class IntroParticle(
    val mark: Offset, val direction: Offset, val radius: Float,
    val phase: Float, val color: Color,
)

private fun introParticles(): List<IntroParticle> {
    val random = Random(417)
    val colors = listOf(Color(0xFF00EBFF), Color(0xFF477DFF), Color(0xFFFF45E7))
    return List(360) { i ->
        val vertical = i < 220
        val along = random.nextFloat()
        val inset = (random.nextFloat() - 0.5f) * 0.105f
        val mark = if (vertical) {
            Offset(-0.25f + inset, -0.44f + along * 0.865f)
        } else {
            Offset(-0.23f + along * 0.57f, 0.39f + inset)
        }
        val phase = random.nextFloat() * 2f * PI.toFloat()
        val direction = Offset(cos(phase), sin(phase))
        val color = if (vertical && along < 0.62f) colors[0] else colors[1 + random.nextInt(2)]
        IntroParticle(mark, direction, 0.0025f + random.nextFloat() * 0.0038f, phase, color)
    }
}

private fun DrawScope.drawIntroParticle(
    p: IntroParticle, time: Float, gather: Float, scatter: Float, opacity: Float, unit: Float,
) {
    val breath = sin(time * 5f + p.phase)
    val drift = p.direction * (0.55f * (1f - gather) + scatter * (0.32f + p.radius * 75f))
    val point = center + (p.mark + drift + p.direction * (0.004f * breath)) * unit
    val radius = p.radius * unit * (0.86f + 0.22f * gather + 0.12f * breath)
    val brightness = opacity * (0.60f + 0.31f * gather + 0.08f * breath)
    drawCircle(p.color.copy(alpha = brightness * 0.09f), radius * 3.8f, point)
    drawCircle(p.color.copy(alpha = brightness * 0.25f), radius * 1.9f, point)
    drawCircle(p.color.copy(alpha = brightness), radius, point)
    drawCircle(Color.White.copy(alpha = brightness * 0.74f), radius * 0.43f, point)
}

private fun smoothstep(value: Float): Float {
    val x = value.coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}
