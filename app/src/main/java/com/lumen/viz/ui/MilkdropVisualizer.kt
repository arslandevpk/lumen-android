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
import com.lumen.viz.diagnostics.DiagnosticsSession
import com.lumen.viz.diagnostics.LumenTelemetry
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

private const val MILKDROP_FPS = 120f
private const val MILKDROP_FRAME_NS = 1_000_000_000L / 120

@Composable
internal fun MilkdropVisualizer(audio: MilkdropAudio?, modifier: Modifier, entry: Entry, onLoaded: (Boolean) -> Unit) {
    var failed by remember { mutableStateOf(false) }
    Box(modifier, contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { context -> MilkdropView(context, entry) { failed = it; onLoaded(it) } },
            modifier = Modifier.fillMaxSize(),
            update = { it.submit(audio) },
        )
        if (failed) Text("Could not render the MilkDrop preset.", color = Color.White)
    }
}

private class MilkdropView(context: Context, entry: Entry, private val onFailure: (Boolean) -> Unit) : GLSurfaceView(context), DefaultLifecycleObserver {
    private val bundledAsset = entry.asset
    private val presetTag = if (entry.file == null) entry.id else "IMPORTED_MILK"
    private val pendingAudio = AtomicReference<MilkdropAudio?>(null)
    private val renderer = MilkdropRenderer()
    private var owner: LifecycleOwner? = null
    private var nextFrameNs = 0L

    init {
        renderer.presetPath = entry.file?.absolutePath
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
        var presetPath: String? = null
        private var handle = 0L
        private var rendered = false
        private var lastAudio: MilkdropAudio? = null
        private var cursor = MilkSampleCursor()
        private var width = 0
        private var height = 0
        private val health = com.lumen.viz.diagnostics.RenderWindow("projectm")
        private var renderedFrames = 0L
        private var nativePcmSubmissionCount = 0L

        private var firstNs = 0L
        private var previousNs = 0L
        private var slowGaps = 0L
        private var duplicateFrames = 0L
        private var agesNs = 0.0
        private var ages = 0L
        private var intensitySum = 0.0
        private var audioFrames = 0L
        private var lastSource = "unknown"
        private var lastSensitivity = 0f

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val error = ByteArray(512)
            handle = try {
                val path = presetPath ?: run {
                    val asset = requireNotNull(bundledAsset)
                    val preset = File(context.cacheDir, asset)
                    context.assets.open(asset).use { input ->
                        preset.outputStream().use { output -> input.copyTo(output) }
                    }
                    preset.absolutePath
                }
                MilkdropNative.create(path, error)
            } catch (e: java.io.IOException) {
                android.util.Log.e("LumenMilkdrop", "Unable to prepare $presetTag", e)
                0L
            } catch (e: LinkageError) {
                android.util.Log.e("LumenMilkdrop", "Native renderer unavailable", e)
                0L
            }
            val failed = handle == 0L
            if (failed) {
                val gpu = android.opengl.GLES30.glGetString(android.opengl.GLES30.GL_RENDERER) ?: "unknown"
                LumenTelemetry.enqueue {
                    // Never send filenames, shader text or arbitrary imported preset strings.
                    val message = error.decodeToString().lowercase()
                    val reason = listOf("shader", "compile", "link", "syntax", "parse", "texture", "file")
                        .firstOrNull { it in message } ?: "initialization"
                    LumenTelemetry.onPresetLoadFailed(presetTag, reason, gpu)
                }
            }
            if (DiagnosticsSession.isActive()) {
                DiagnosticsSession.event("renderer_initialized", mapOf(
                    "preset" to presetTag,
                    "renderer" to "native-projectm-opengl",
                    "initialized" to (!failed).toString(),
                    "backend" to "OpenGL ES 3",
                ))
            }
            post { if (isAttachedToWindow) onFailure(failed) }
            rendered = false
            lastAudio = null
            cursor.reset()
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            this.width = width
            this.height = height
            if (DiagnosticsSession.isActive()) {
                DiagnosticsSession.event("renderer_surface_changed", mapOf(
                    "preset" to presetTag, "widthPx" to width.toString(), "heightPx" to height.toString(),
                ))
            }
            if (handle != 0L) MilkdropNative.resize(handle, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            if (handle == 0L) return
            val audio = pendingAudio.get()
            val diagnosticsActive = DiagnosticsSession.isActive()
            val renderStartNs = if (diagnosticsActive) System.nanoTime() else 0L
            val pcm = when {
                audio == null -> { cursor.reset(); null }
                audio === lastAudio -> null
                else -> cursor.take(audio, System.nanoTime())
            }
            val now = System.nanoTime()
            if (firstNs == 0L) firstNs = now
            if (previousNs != 0L && now - previousNs > 50_000_000L) slowGaps++
            previousNs = now
            if (audio != null) {
                if (audio === lastAudio) duplicateFrames++
                lastSource = audio.sourceName
                lastSensitivity = audio.sensitivity
                intensitySum += audio.intensity
                audioFrames++
                if (audio.sampleCapturedAtNs in 1L..now) {
                    agesNs += now - audio.sampleCapturedAtNs
                    ages++
                }
            }
            lastAudio = audio
            MilkdropNative.render(handle, pcm, if (audio?.right == null) 1 else 2)
            if (pcm != null) nativePcmSubmissionCount++
            health.drawn(presetTag)
            renderedFrames++
            if (diagnosticsActive) DiagnosticsSession.recordRendererInput(mapOf(
                "analysisFrameId" to (audio?.analysisFrameId?.toString() ?: "0"),
                "sampleStartId" to (audio?.sampleStartId?.toString() ?: "0"),
                "sampleEndId" to (audio?.sampleEndId?.toString() ?: "0"),
                "inputFrameOrSampleRangeId" to
                    "${audio?.analysisFrameId ?: 0}:${audio?.sampleStartId ?: 0}-${audio?.sampleEndId ?: 0}",
                "captureSource" to (audio?.sourceName ?: "unavailable"),
                "sourceImplementation" to (audio?.implementation ?: "unavailable"),
                "preset" to presetTag,
                "renderer" to "native-projectm-opengl",
                "consumptionClass" to "unverified",
                "directPcmSamplesReadByPreset" to "unverified",
                "fftDerivedValuesReadByPreset" to "unverified",
                "pcmDerivedFeatures" to "native internal consumption is not observable from Kotlin",
                "requestedFftSize" to (audio?.requestedFftSize?.toString() ?: "unavailable"),
                "effectiveFftSize" to (audio?.effectiveFftSize?.toString() ?: "unavailable"),
                "sensitivity" to (audio?.sensitivity?.toString() ?: "unavailable"),
                "appliedSensitivity" to (audio?.sensitivity?.toString() ?: "unavailable"),
                "inputChannels" to if (audio?.right == null) "1" else "2",
                "channelFormat" to "${if (audio?.right == null) 1 else 2}/${audio?.channelMask ?: 0}/${audio?.encoding ?: "unavailable"}",
                "pcmRawOrProcessed" to (audio?.pcmRawOrProcessed ?: "unavailable"),
                "downmixed" to "false",
                "resampled" to "false",
                "fallback" to (audio?.fallback ?: "no audio frame"),
                "silenceSubstitution" to "false",
                "staleInputReuse" to (pcm == null).toString(),
                "inputObservationPoint" to "Kotlin JNI submission; native null-buffer behavior unverified",
                "nativePcmSubmission" to if (pcm != null) "PCM buffer submitted to JNI" else "no new PCM buffer submitted",
                "sampleRateHz" to (audio?.sampleRate?.toString() ?: "unavailable"),
                "pcmFramesSubmitted" to (pcm?.size?.div(if (audio?.right == null) 1 else 2)?.toString() ?: "0"),
                "audioInputReused" to (pcm == null).toString(),
                "nativePcmSubmissionCount" to nativePcmSubmissionCount.toString(),
                "sampleAgeNs" to if (audio != null && audio.sampleCapturedAtNs > 0) {
                    (System.nanoTime() - audio.sampleCapturedAtNs).toString()
                } else "unavailable",
                "intensity" to (audio?.intensity?.toString() ?: "unavailable"),
            ))
            if (diagnosticsActive) {
                DiagnosticsSession.recordRender(
                    audio?.analysisFrameId ?: 0, presetTag, "native-projectm-opengl",
                    renderStartNs, System.nanoTime() - renderStartNs, width, height,
                    audio?.intensity ?: 0f, renderedFrames,
                )
            }
            if (!rendered) {
                rendered = true
                android.util.Log.i("LumenMilkdrop", "$presetTag rendered its first frame")
            }
        }

        fun release() {
            if (renderedFrames > 0) {
                val fps = if (previousNs > firstNs)
                    (renderedFrames - 1) * 1e9f / (previousNs - firstNs) else 0f
                val age = if (ages > 0) (agesNs / ages / 1e6).toFloat() else -1f
                val intensity = (intensitySum / maxOf(audioFrames, 1L)).toFloat()
                val gaps = slowGaps
                val submitted = nativePcmSubmissionCount
                val duplicates = duplicateFrames + cursor.duplicates
                val clamps = cursor.clampedDeltas
                val sensitivity = lastSensitivity
                val source = lastSource
                LumenTelemetry.enqueue {
                    LumenTelemetry.reportSessionSummary(presetTag, source, fps, gaps,
                        submitted, age, clamps, duplicates, sensitivity, intensity)
                }
            }
            renderedFrames = 0L
            firstNs = 0L
            previousNs = 0L
            slowGaps = 0L
            nativePcmSubmissionCount = 0L
            duplicateFrames = 0L
            agesNs = 0.0
            ages = 0L
            audioFrames = 0L
            intensitySum = 0.0
            lastSource = "unknown"
            lastSensitivity = 0f
            cursor = MilkSampleCursor()
            if (handle != 0L) MilkdropNative.destroy(handle)
            handle = 0L
        }
    }
}

private object MilkdropNative {
    init {
        System.loadLibrary("lumen_milkdrop")
    }

    external fun create(presetPath: String, error: ByteArray): Long
    external fun resize(handle: Long, width: Int, height: Int)
    external fun render(handle: Long, pcm: FloatArray?, channels: Int)
    external fun destroy(handle: Long)
}
