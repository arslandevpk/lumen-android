// Derived from Velo Visualiser by Rory Gallagher and contributors (https://github.com/rorygallagher2024/velo-visualiser).
// Upstream revision: 1e7b5de5bc4c6f358680b999d74965d656150263. Modified for Lumen on 2026-11-26.
// SPDX-License-Identifier: GPL-3.0-only

package com.lumen.viz.ui.velo

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Visual 16 — "Audio Web".
 *
 * A reactive network of points and connecting lines.
 *   - Lows -> Points vibrate and move faster.
 *   - Mids -> Line brightness and thickness react to audio energy.
 *   - Highs -> Individual points "flare" bright white.
 */
class AudioWebScene : GlScene {

    companion object {
        private const val POINTS_COUNT = 80
        private const val MAX_DIST = 0.35f
        private const val POINT_SIZE = 16f

        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPos;
            uniform float u_pointSize;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                gl_PointSize = u_pointSize;
            }
        """

        private const val FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            uniform vec3 u_color;
            uniform bool u_isPoint;
            uniform float u_dim;
            out vec4 fragColor;
            void main() {
                if (!u_isPoint) {
                    fragColor = vec4(u_color * u_dim, 1.0);
                    return;
                }
                vec2 p = gl_PointCoord * 2.0 - 1.0;
                float radius = length(p);
                float halo = exp(-radius * radius * 4.0) * (1.0 - smoothstep(0.66, 1.0, radius));
                float core = 1.0 - smoothstep(0.10, 0.30, radius);
                fragColor = vec4((u_color * halo + vec3(2.65) * core) * u_dim, 1.0);
            }
        """
    }

    private class Point(var x: Float, var y: Float, var vx: Float, var vy: Float)

    private val points = Array(POINTS_COUNT) {
        Point(
            Random.nextFloat() * 2f - 1f,
            Random.nextFloat() * 2f - 1f,
            (Random.nextFloat() * 2f - 1f) * 0.1f,
            (Random.nextFloat() * 2f - 1f) * 0.1f
        )
    }

    private val pointBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(POINTS_COUNT * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    // Line buffer: worst case all points connected (too many),
    // but in practice we'll limit connections per point to keep it sane.
    private val lineBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(POINTS_COUNT * POINTS_COUNT * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private var program = 0
    private var aPos = 0
    private var uPointSize = 0
    private var uColor = 0
    private var uIsPoint = 0
    private var uDim = 0

    private var aspect = 1f
    private var pointScale = 1f
    private val renderX = FloatArray(POINTS_COUNT)
    private val renderY = FloatArray(POINTS_COUNT)
    private var lastTime = -1f
    private var vertexBuffer = 0

    override fun onCreated() {
        val bufferNames = IntArray(1)
        GLES20.glGenBuffers(1, bufferNames, 0)
        vertexBuffer = bufferNames[0]
        program = ShaderUtil.buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        uPointSize = GLES20.glGetUniformLocation(program, "u_pointSize")
        uColor = GLES20.glGetUniformLocation(program, "u_color")
        uIsPoint = GLES20.glGetUniformLocation(program, "u_isPoint")
        uDim = GLES20.glGetUniformLocation(program, "u_dim")
    }

    override fun onResize(width: Int, height: Int, aspect: Float) {
        this.aspect = aspect
        pointScale = (width / 1080f).coerceIn(0.65f, 2.2f)
    }

    override fun draw(pcm: FloatArray, bands: FloatArray, intensity: Float, timeSec: Float, dim: Float) {
        val dt = if (lastTime < 0f) 0.016f else (timeSec - lastTime).coerceIn(0f, 0.05f)
        lastTime = timeSec

        val low = bands[0]
        val mid = bands[1]
        val high = bands[2]

        // Displace the same vertices used by the nodes and links on every audio frame.
        val expansion = 1f + low * 0.21f
        val displacement = intensity * 0.16f
        val xScale = 1f / maxOf(aspect, 1f)
        val speedMult = 1f + low * 4.5f
        val linkRadius = MAX_DIST * (0.72f + 0.52f * mid)
        pointBuffer.clear()
        for (i in points.indices) {
            val p = points[i]
            p.x += p.vx * dt * speedMult
            p.y += p.vy * dt * speedMult

            // Bounce
            if (p.x < -1f || p.x > 1f) p.vx *= -1f
            if (p.y < -1f || p.y > 1f) p.vy *= -1f

            p.x = p.x.coerceIn(-1f, 1f)
            p.y = p.y.coerceIn(-1f, 1f)

            val phase = p.x * 8f + p.y * 5f
            renderX[i] = p.x * expansion + sin(phase) * displacement
            renderY[i] = p.y * expansion + cos(phase) * displacement
            pointBuffer.put(renderX[i] * xScale).put(renderY[i])
        }
        pointBuffer.position(0)

        // Find connections
        lineBuffer.clear()
        var lineCount = 0
        for (i in 0 until POINTS_COUNT) {
            for (j in i + 1 until POINTS_COUNT) {
                val dx = (renderX[i] - renderX[j]) * xScale * aspect
                val dy = renderY[i] - renderY[j]
                val distSq = dx * dx + dy * dy
                if (distSq < linkRadius * linkRadius) {
                    lineBuffer.put(renderX[i] * xScale).put(renderY[i])
                    lineBuffer.put(renderX[j] * xScale).put(renderY[j])
                    lineCount++
                }
            }
        }
        lineBuffer.position(0)

        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE)
        GLES20.glUseProgram(program)
        GLES20.glUniform1f(uDim, dim)

        // Draw lines
        GLES20.glUniform1i(uIsPoint, 0)
        GLES20.glUniform3f(uColor, 0.29f + mid * 0.50f, 0.54f + mid * 0.43f, 0.98f + mid * 0.58f)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vertexBuffer)
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, (lineCount * 2) * 8, lineBuffer, GLES20.GL_STREAM_DRAW)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, 0)
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, lineCount * 2)

        // Draw points
        GLES20.glUniform1i(uIsPoint, 1)
        GLES20.glUniform3f(uColor, 0.42f + high * 0.60f, 0.92f + high * 0.32f, 1.80f)
        GLES20.glUniform1f(uPointSize, (POINT_SIZE + intensity * 9f + high * 12f) * pointScale)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vertexBuffer)
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, (POINTS_COUNT) * 8, pointBuffer, GLES20.GL_STREAM_DRAW)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, 0)
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, POINTS_COUNT)

        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    }
}
