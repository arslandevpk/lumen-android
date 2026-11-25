package com.lumen.viz.ui

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.lumen.viz.audio.Frame
import com.lumen.viz.model.VizMode
import com.lumen.viz.ui.velo.AudioWebScene
import com.lumen.viz.ui.velo.PostProcessor
import com.lumen.viz.ui.velo.StarscapeScene
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

@Composable
internal fun VeloParticleVisualizer(mode: VizMode, frame: Frame, frameTimeMs: Long, modifier: Modifier) {
    key(mode) {
        var failed by remember { mutableStateOf(false) }
        Box(modifier, contentAlignment = Alignment.Center) {
            AndroidView(
                factory = { context -> VeloParticleView(context, mode) { failed = true } },
                modifier = Modifier.fillMaxSize(),
                update = { it.submit(frame, frameTimeMs) },
            )
            if (failed) Text("Could not start the particle renderer.", color = Color.White)
        }
    }
}

private class VeloParticleView(
    context: Context,
    private val mode: VizMode,
    private val onFailure: () -> Unit,
) : GLSurfaceView(context), DefaultLifecycleObserver {
    private data class Input(val bands: FloatArray, val intensity: Float, val timeMs: Long)

    private val latest = AtomicReference(Input(FloatArray(3), 0f, 0L))
    private var owner: LifecycleOwner? = null

    init {
        setEGLContextClientVersion(3)
        setRenderer(ParticleRenderer())
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun submit(frame: Frame, timeMs: Long) {
        val bands = FloatArray(3)
        for (i in frame.bars.indices) {
            val group = i * bands.size / frame.bars.size
            bands[group] = maxOf(bands[group], frame.bars[i])
        }
        latest.set(Input(bands, frame.intensity, timeMs))
        requestRender()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        owner = findViewTreeLifecycleOwner()
        owner?.lifecycle?.addObserver(this)
    }

    override fun onDetachedFromWindow() {
        owner?.lifecycle?.removeObserver(this)
        owner = null
        super.onDetachedFromWindow()
    }

    override fun onResume(owner: LifecycleOwner) = super<GLSurfaceView>.onResume()
    override fun onPause(owner: LifecycleOwner) = super<GLSurfaceView>.onPause()

    private inner class ParticleRenderer : GLSurfaceView.Renderer {
        private lateinit var scene: com.lumen.viz.ui.velo.GlScene
        private val postProcessor = PostProcessor()
        private var startMs: Long? = null
        private var ready = false
        private var reportedFrame = false
        private var width = 1
        private var height = 1

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            startMs = null
            reportedFrame = false
            renderSafely {
                scene = if (mode == VizMode.CONSTELLATION) AudioWebScene() else StarscapeScene()
                scene.onCreated()
                postProcessor.onCreated()
                ready = true
            }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            this.width = width.coerceAtLeast(1)
            this.height = height.coerceAtLeast(1)
            if (!ready) return
            renderSafely {
                scene.onResize(this.width, this.height, this.width.toFloat() / this.height)
                postProcessor.resize(this.width, this.height)
            }
        }

        override fun onDrawFrame(gl: GL10?) {
            if (!ready) return
            renderSafely {
                val input = latest.get()
                val first = startMs ?: input.timeMs.also { startMs = it }
                val timeSec = (input.timeMs - first).coerceAtLeast(0L) / 1000f
                if (postProcessor.isReady) {
                    postProcessor.beginScene()
                } else {
                    GLES20.glViewport(0, 0, width, height)
                }
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                scene.draw(input.bands, input.intensity, timeSec, 1f)
                if (postProcessor.isReady) {
                    postProcessor.present(1.30f + 1.05f * input.intensity, 1.04f + 0.14f * input.intensity,
                        0f, 1.10f, 1f, 1f, 1f)
                }
                if (!reportedFrame) {
                    val error = GLES20.glGetError()
                    check(error == GLES20.GL_NO_ERROR) { "OpenGL error 0x${error.toString(16)}" }
                    reportedFrame = true
                    Log.i("LumenParticles", "${mode.label} rendered its first frame")
                }
            }
        }

        private inline fun renderSafely(draw: () -> Unit) {
            try {
                draw()
            } catch (error: RuntimeException) {
                ready = false
                Log.e("LumenParticles", "${mode.label} rendering failed", error)
                post { onFailure() }
            }
        }
    }
}
