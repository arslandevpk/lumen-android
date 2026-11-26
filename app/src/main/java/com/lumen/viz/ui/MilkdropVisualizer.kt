package com.lumen.viz.ui

import android.content.Context
import android.opengl.GLSurfaceView
import android.view.Surface
import android.view.SurfaceHolder
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.lumen.viz.audio.MilkdropAudio
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

private const val MILKDROP_FPS = 120f
private const val MILKDROP_FRAME_NS = 1_000_000_000L / 120

@Composable
internal fun MilkdropVisualizer(audio: MilkdropAudio?, modifier: Modifier) {
    var failed by remember { mutableStateOf(false) }
    Box(modifier, contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { context -> MilkdropView(context) { failed = it } },
            modifier = Modifier.fillMaxSize(),
            update = { it.submit(audio) },
        )
        if (failed) Text("Could not render the MilkDrop preset.", color = Color.White)
    }
}

private class MilkdropView(context: Context, private val onFailure: (Boolean) -> Unit) : GLSurfaceView(context), DefaultLifecycleObserver {
    private val pendingAudio = AtomicReference<MilkdropAudio?>(null)
    private val renderer = MilkdropRenderer()
    private var owner: LifecycleOwner? = null
    private var nextFrameNs = 0L

    init {
        val preset = File(context.cacheDir, "reflections-on-black-tiles.milk")
        context.assets.open(preset.name).use { input ->
            preset.outputStream().use { output -> input.copyTo(output) }
        }
        renderer.presetPath = preset.absolutePath
        setEGLContextClientVersion(3)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        super.surfaceChanged(holder, format, width, height)
        if (holder.surface.isValid) {
            holder.surface.setFrameRate(MILKDROP_FPS, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        }
    }

    fun submit(audio: MilkdropAudio?) {
        pendingAudio.set(audio)
        val now = System.nanoTime()
        // Track the deadline across display callbacks. Never skip inside onDrawFrame,
        // because GLSurfaceView would still swap a buffer that was not drawn.
        if (nextFrameNs != 0L && now + 1_000_000L < nextFrameNs) return
        nextFrameNs = if (nextFrameNs == 0L || now - nextFrameNs >= MILKDROP_FRAME_NS) {
            now + MILKDROP_FRAME_NS
        } else {
            nextFrameNs + MILKDROP_FRAME_NS
        }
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
        pauseRenderer()
        super.onDetachedFromWindow()
    }

    override fun onResume(owner: LifecycleOwner) {
        nextFrameNs = 0L
        super<GLSurfaceView>.onResume()
    }

    override fun onPause(owner: LifecycleOwner) {
        pauseRenderer()
    }

    private fun pauseRenderer() {
        queueEvent { renderer.release() }
        super<GLSurfaceView>.onPause()
    }

    private inner class MilkdropRenderer : GLSurfaceView.Renderer {
        lateinit var presetPath: String
        private var handle = 0L
        private var rendered = false
        private var lastAudio: MilkdropAudio? = null
        private var lastAudioTime = 0L

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            handle = try {
                MilkdropNative.create(presetPath)
            } catch (e: LinkageError) {
                android.util.Log.e("LumenMilkdrop", "Native renderer unavailable", e)
                0L
            }
            val failed = handle == 0L
            post { onFailure(failed) }
            rendered = false
            lastAudio = null
            lastAudioTime = 0L
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            if (handle != 0L) MilkdropNative.resize(handle, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            if (handle == 0L) return
            val audio = pendingAudio.get()
            val now = System.nanoTime()
            val pcm = if (audio != null && audio !== lastAudio) {
                val elapsed = if (lastAudioTime == 0L) 1.0 / MILKDROP_FPS else (now - lastAudioTime) / 1e9
                lastAudioTime = now
                val count = (elapsed * audio.sampleRate).toInt().coerceIn(1, audio.left.size)
                val start = audio.left.size - count
                val right = audio.right
                if (right == null) {
                    audio.left.copyOfRange(start, audio.left.size)
                } else {
                    FloatArray(count * 2) { i -> if (i % 2 == 0) audio.left[start + i / 2] else right[start + i / 2] }
                }
            } else {
                if (audio == null) lastAudioTime = 0L
                null
            }
            lastAudio = audio
            MilkdropNative.render(handle, pcm, if (audio?.right == null) 1 else 2)
            if (!rendered) {
                rendered = true
                android.util.Log.i("LumenMilkdrop", "Reflections rendered its first frame")
            }
        }

        fun release() {
            if (handle != 0L) MilkdropNative.destroy(handle)
            handle = 0L
        }
    }
}

private object MilkdropNative {
    init {
        System.loadLibrary("lumen_milkdrop")
    }

    external fun create(presetPath: String): Long
    external fun resize(handle: Long, width: Int, height: Int)
    external fun render(handle: Long, pcm: FloatArray?, channels: Int)
    external fun destroy(handle: Long)
}
