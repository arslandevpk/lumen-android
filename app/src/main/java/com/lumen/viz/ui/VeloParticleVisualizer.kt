package com.lumen.viz.ui

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.Surface
import android.view.SurfaceHolder
import android.util.Log
import com.lumen.viz.BuildConfig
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
import com.lumen.viz.audio.FilePlaybackSample
import com.lumen.viz.audio.Frame
import com.lumen.viz.audio.MilkdropAudio
import com.lumen.viz.audio.StereoVisualFeatures
import com.lumen.viz.diagnostics.DiagnosticsSession
import com.lumen.viz.model.VizMode
import com.lumen.viz.ui.velo.BeatPulse
import com.lumen.viz.ui.velo.AudioWebScene
import com.lumen.viz.ui.velo.ChromaticDotsScene
import com.lumen.viz.ui.velo.ElectricIrisScene
import com.lumen.viz.ui.velo.IntroLogoScene
import com.lumen.viz.ui.velo.LedMatrixScene
import com.lumen.viz.ui.velo.OdysseyScene
import com.lumen.viz.ui.velo.PcmTransient
import kotlin.math.exp
import kotlin.math.sin
import com.lumen.viz.ui.velo.PostProcessor
import com.lumen.viz.ui.velo.StereoPresetAudio
import com.lumen.viz.ui.velo.VeloAudioRouting
import com.lumen.viz.ui.velo.VeloRenderMetrics
import com.lumen.viz.ui.velo.SlipstreamScene
import com.lumen.viz.ui.velo.StarscapeScene
import com.lumen.viz.ui.velo.StrangeAttractorScene
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.opengles.GL10

@Composable
internal fun VeloParticleVisualizer(
    mode: VizMode, frame: Frame, frameTimeMs: Long, modifier: Modifier,
    hdrEnabled: Boolean, hdrGlow: HdrGlow,
) {
    VeloParticleSurface(mode, frame, frameTimeMs, modifier, hdrEnabled, hdrGlow)
}

@Composable
internal fun VeloParticleSurface(
    mode: VizMode?, frame: Frame?, frameTimeMs: Long, modifier: Modifier,
    hdrEnabled: Boolean = false, hdrGlow: HdrGlow = HdrGlow.OFF,
) {
    key(mode, hdrEnabled) {
        var failed by remember { mutableStateOf(false) }
        Box(modifier, contentAlignment = Alignment.Center) {
            AndroidView(
                factory = { context -> VeloParticleView(context, mode, hdrEnabled) { failed = true } },
                modifier = Modifier.fillMaxSize(),
                update = { it.submit(frame, frameTimeMs, hdrGlow) },
            )
            if (failed) Text("Could not start the particle renderer.", color = Color.White)
        }
    }
}

private val EMPTY_BANDS = FloatArray(0)
private val EMPTY_PCM = FloatArray(256)
private val EMPTY_SPECTRUM = FloatArray(128)
private const val INTRO_FPS = 90f
private const val INTRO_FRAME_NS = 1_000_000_000L / 90
private const val VELO_MONO_SATURATION = 0f
private const val VELO_MONO_TINT_R = 0.55f
private const val VELO_MONO_TINT_G = 1f
private const val VELO_MONO_TINT_B = 0.7f

private class VeloParticleView(
    context: Context,
    private val mode: VizMode?,
    private val hdrEnabled: Boolean,
    private val onFailure: () -> Unit,
) : GLSurfaceView(context), DefaultLifecycleObserver {
    private data class Input(
        val bands: FloatArray,
        val intensity: Float,
        val pcm: FloatArray,
        val spectrum: FloatArray,
        val timeMs: Long,
        val filePlaybackSample: FilePlaybackSample? = null,
        val effectiveFftSize: Int? = null,
        val analysisFrameId: Long = 0,
        val sensitivity: Float = 1f,
        val sourceName: String = "unavailable",
        val sampleStartId: Long = 0,
        val sampleEndId: Long = 0,
        val requestedFftSize: Int = 0,
        val inputChannels: Int = 1,
        val channelConversion: String = "mono",
        val channelMask: Int = 0,
        val encoding: String = "unavailable",
        val inputImplementation: String = "unavailable",
        val inputFallback: String = "none",
        val pcmRawOrProcessed: String = "unavailable",
        val sampleRateHz: Int = 0,
        val stereoFeatures: StereoVisualFeatures? = null,
        val stereoPcm: MilkdropAudio? = null,
    )

    private val latest = AtomicReference(Input(FloatArray(3), 0f, EMPTY_PCM, EMPTY_SPECTRUM, 0L))
    private var owner: LifecycleOwner? = null
    private var nextIntroFrameNs = 0L

    init {
        setEGLContextClientVersion(3)
        if (mode != null) setEGLConfigChooser(HdrSurfaceConfig(hdrEnabled))
        setRenderer(ParticleRenderer())
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        super.surfaceChanged(holder, format, width, height)
        if (holder.surface.isValid) {
            val requestedRate = when (mode) {
                null -> INTRO_FPS
                else -> if (mode.usesVeloRenderer) 120f else return
            }
            holder.surface.setFrameRate(requestedRate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        }
    }

    @Volatile private var glow = HdrGlow.OFF

    fun submit(frame: Frame?, timeMs: Long, hdrGlow: HdrGlow) {
        glow = hdrGlow
        if (mode == null) {
            val now = System.nanoTime()
            if (nextIntroFrameNs != 0L && now + 1_000_000L < nextIntroFrameNs) return
            nextIntroFrameNs = if (nextIntroFrameNs == 0L || now - nextIntroFrameNs >= INTRO_FRAME_NS) {
                now + INTRO_FRAME_NS
            } else {
                nextIntroFrameNs + INTRO_FRAME_NS
            }
        }
        val bars = frame?.bars ?: EMPTY_BANDS
        val bands = VeloAudioRouting.groupBands(bars)
        val stereoFeatures = frame?.stereoVisualFeatures
        val pcm = if (stereoFeatures != null) {
            EMPTY_PCM
        } else if (mode?.usesVeloRenderer == true) {
            val audio = frame?.milkdropAudio
            when {
                audio != null && audio.left.isNotEmpty() -> {
                    val right = audio.right?.takeIf { it.isNotEmpty() }
                    if (right == null) audio.left
                    else FloatArray(minOf(audio.left.size, right.size)) { i ->
                        (audio.left[i] + right[i]) * 0.5f
                    }
                }
                frame != null && frame.intensity > 0f && frame.wave.isNotEmpty() ->
                    FloatArray(frame.wave.size) { (frame.wave[it] - 0.5f) * 2f }
                else -> EMPTY_PCM
            }
        } else {
            EMPTY_PCM
        }
        val stereoInput = mode?.usesVeloRenderer == true && frame?.milkdropAudio?.right != null
        val inputChannels = if (stereoInput) 2 else 1
        val sourceSpectrum = frame?.spectrum
        val spectrum = if (mode == VizMode.POCKET_LED && bars.isNotEmpty()) {
            bars
        } else if (sourceSpectrum?.size == 128) {
            sourceSpectrum
        } else if (bars.isEmpty()) {
            EMPTY_SPECTRUM
        } else {
            FloatArray(128) { i ->
                val position = i * (bars.lastIndex.toFloat() / 127f)
                val lower = position.toInt()
                val upper = (lower + 1).coerceAtMost(bars.lastIndex)
                bars[lower] + (bars[upper] - bars[lower]) * (position - lower)
            }
        }
        latest.set(
            Input(bands, frame?.intensity ?: 0f, pcm, spectrum, timeMs,
                frame?.filePlaybackSample, frame?.effectiveFftSize,
                frame?.frameId ?: 0, frame?.sensitivity ?: 1f,
                frame?.sourceName ?: "unavailable",
                frame?.sampleStartId ?: 0, frame?.sampleEndId ?: 0,
                frame?.requestedFftSize ?: 0, inputChannels,
                when {
                    stereoFeatures != null -> "separate_left_right_through_renderer"
                    stereoInput -> "stereo_averaged_to_mono_before_Velo_renderer"
                    else -> "mono_or_synthetic"
                },
                frame?.inputChannelMask ?: 0,
                frame?.inputEncoding ?: "unavailable",
                frame?.inputImplementation ?: "unavailable",
                frame?.inputFallback ?: "none",
                if (stereoFeatures != null || pcm.isNotEmpty()) "processed_by_signalFrame_sensitivity_gain" else "no_PCM_array",
                frame?.sampleRateHz ?: 0,
                stereoFeatures,
                frame?.milkdropAudio?.takeIf { stereoFeatures != null },
            ),
        )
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

    override fun onResume(owner: LifecycleOwner) {
        nextIntroFrameNs = 0L
        super<GLSurfaceView>.onResume()
    }
    override fun onPause(owner: LifecycleOwner) = super<GLSurfaceView>.onPause()

    private inner class ParticleRenderer : GLSurfaceView.Renderer {
        private lateinit var scene: com.lumen.viz.ui.velo.GlScene
        private val introScene = if (mode == null) IntroLogoScene() else null
        private val label = mode?.label ?: "Lumen intro"
        private val postProcessor = PostProcessor(if (hdrEnabled) 0.82f else 0.68f)
        private var startMs: Long? = null
        private var ready = false
        private var reportedFrame = false
        private var width = 1
        private var height = 1
        private val health = com.lumen.viz.diagnostics.RenderWindow("opengl")
        private var renderedFrames = 0L
        private var lastConsumedFrameId = -1L

        private val pcmTransient = PcmTransient()
        private val beatPulse = BeatPulse()
        private val leftTransient = PcmTransient()
        private val rightTransient = PcmTransient()
        private val leftBeat = BeatPulse()
        private val rightBeat = BeatPulse()
        private var hdrFormat = "unobserved"
        private var reportedHdrSession: String? = null
        private var reportedHdrGlow: HdrGlow? = null

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            hdrFormat = "unobserved"
            reportedHdrSession = null
            if (config != null) {
                val egl = EGLContext.getEGL() as EGL10
                val display = egl.eglGetCurrentDisplay()
                val value = IntArray(1)
                if (egl.eglGetConfigAttrib(display, config, EGL10.EGL_RED_SIZE, value)) {
                    hdrFormat = when (value[0]) {
                        16 -> if (egl.eglGetConfigAttrib(display, config, 0x3339, value) && value[0] == 0x333B) {
                            "FP16"
                        } else "16_bit_component_type_unverified"
                        10 -> "RGBA1010102"
                        8 -> "RGBA8888_SDR"
                        else -> "${value[0]}_bit"
                    }
                }
            }
            startMs = null
            reportedFrame = false
            pcmTransient.reset()
            leftTransient.reset()
            rightTransient.reset()
            leftBeat.reset()
            rightBeat.reset()
            DiagnosticsSession.event("renderer_initialized", mapOf(
                "preset" to (mode?.name ?: "INTRO"),
                "renderer" to "velo-opengl",
                "backend" to "OpenGL ES 3",
                "initialized" to "true",
            ))
            if (BuildConfig.DEBUG) mode?.takeIf { it.usesVeloRenderer }?.let(VeloRenderMetrics::begin)
            renderSafely {
                if (introScene != null) {
                    introScene.onCreated()
                } else {
                    if (mode?.usesVeloBeatPulse == true) beatPulse.reset()
                    scene = when (mode) {
                        VizMode.STARFIELD -> StarscapeScene()
                        VizMode.SLIPSTREAM -> SlipstreamScene()
                        VizMode.ODYSSEY -> OdysseyScene()
                        VizMode.ELECTRIC_IRIS -> ElectricIrisScene()
                        VizMode.AUDIO_WEB -> AudioWebScene()
                        VizMode.CHROMATIC_DOTS -> ChromaticDotsScene()
                        VizMode.STRANGE_ATTRACTOR -> StrangeAttractorScene()
                        VizMode.POCKET_LED -> LedMatrixScene()
                        else -> error("Unsupported Velo scene mode: $mode")
                    }
                    scene.onCreated()
                }
                postProcessor.onCreated()
                ready = true
            }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            this.width = width.coerceAtLeast(1)
            this.height = height.coerceAtLeast(1)
            DiagnosticsSession.event("renderer_surface_changed", mapOf(
                "preset" to (mode?.name ?: "INTRO"),
                "widthPx" to this.width.toString(),
                "heightPx" to this.height.toString(),
            ))
            if (BuildConfig.DEBUG) {
                mode?.takeIf { it.usesVeloRenderer }?.let {
                    VeloRenderMetrics.surfaceChanged(it, this.width, this.height)
                }
            }
            if (!ready) return
            renderSafely {
                val aspect = this.width.toFloat() / this.height
                if (introScene != null) introScene.onResize(this.width, this.height, aspect)
                else scene.onResize(this.width, this.height, aspect)
                postProcessor.resize(this.width, this.height)
            }
        }

        private fun stereoResponse(input: Input, preset: VizMode, timeSec: Float): StereoPresetAudio? {
            val features = input.stereoFeatures ?: return null
            val pcm = input.stereoPcm ?: return null
            val right = pcm.right ?: return null
            return StereoPresetAudio(
                channelResponse(features.left, pcm.left, leftTransient, leftBeat, preset, timeSec),
                channelResponse(features.right, right, rightTransient, rightBeat, preset, timeSec),
            )
        }

        private fun channelResponse(
            features: FloatArray, pcm: FloatArray, transient: PcmTransient, beat: BeatPulse,
            preset: VizMode, timeSec: Float,
        ): com.lumen.viz.ui.velo.PresetAudioResponse {
            transient.update(pcm, timeSec)
            val dots = preset == VizMode.CHROMATIC_DOTS
            val intensity = if (dots) features.maxOrNull() ?: 0f else 0f
            if (dots) beat.update(pcm, intensity, timeSec)
            return VeloAudioRouting.forPreset(
                preset, pcm, if (dots) VeloAudioRouting.groupBands(features) else EMPTY_BANDS,
                if (dots) EMPTY_SPECTRUM else features, intensity, beat.envelope, beat.beatCount, transient.envelope,
            )
        }

        override fun onDrawFrame(gl: GL10?) {
            if (!ready) return
            val diagnosticsActive = DiagnosticsSession.isActive()
            val renderStartNs = if (diagnosticsActive) System.nanoTime() else 0L
            renderSafely {
                val input = latest.get()
                val first = startMs ?: input.timeMs.also { startMs = it }
                val timeSec = (input.timeMs - first).coerceAtLeast(0L) / 1000f
                val glowIntensity = glow.intensity
                val usePost = postProcessor.isReady
                if (usePost) {
                    postProcessor.beginScene()
                } else {
                    GLES20.glViewport(0, 0, width, height)
                }
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                if (introScene != null) {
                    if (diagnosticsActive) DiagnosticsSession.recordRendererInput(mapOf(
                        "analysisFrameId" to input.analysisFrameId.toString(),
                        "sampleStartId" to input.sampleStartId.toString(),
                        "sampleEndId" to input.sampleEndId.toString(),
                        "captureSource" to input.sourceName,
                        "sourceImplementation" to input.inputImplementation,
                        "preset" to "INTRO",
                        "consumptionClass" to "Neither",
                        "directPcmSamplesReadByPreset" to "false",
                        "fftDerivedValuesReadByPreset" to "false",
                        "pcmDerivedFeatures" to "none",
                        "channelFormat" to "${input.inputChannels}/${input.channelMask}/${input.encoding}",
                        "pcmRawOrProcessed" to "not_consumed",
                        "pcmDownmixedOrResampled" to "not_applicable",
                        "effectiveFftSize" to "not_used",
                        "appliedSensitivity" to "not_used",
                        "fallback" to input.inputFallback,
                        "silenceSubstitution" to "not_applicable",
                        "staleInputReuse" to (input.analysisFrameId == lastConsumedFrameId).toString(),
                    ))
                    drawIntro(introScene, input.timeMs / 1000f)
                    if (postProcessor.isReady) postProcessor.present(1.5f, 1f, 0f, 1f, 1f, 1f, 1f)
                } else {
                    pcmTransient.update(input.pcm, timeSec)
                    if (mode?.usesVeloBeatPulse == true) {
                        beatPulse.update(input.pcm, input.intensity, timeSec)
                    }
                    val sceneMode = checkNotNull(mode)
                    val stereo = stereoResponse(input, sceneMode, timeSec)
                    val scenePunch = stereo?.let { maxOf(it.left.beat, it.right.beat) } ?: beatPulse.envelope
                    val audio = VeloAudioRouting.forPreset(
                        sceneMode,
                        input.pcm,
                        input.bands,
                        input.spectrum,
                        input.intensity,
                        if (sceneMode.usesVeloBeatPulse) beatPulse.envelope else 0f,
                        if (sceneMode.usesVeloBeatPulse) beatPulse.beatCount else 0,
                        pcmTransient.envelope,
                    ).copy(stereo = stereo)
                    val readsPcmArray = sceneMode == VizMode.SLIPSTREAM && audio.pcm != null
                    val pcmDerivedFeatures = when (sceneMode) {
                        VizMode.STARFIELD, VizMode.ELECTRIC_IRIS, VizMode.AUDIO_WEB,
                        VizMode.CHROMATIC_DOTS, VizMode.STRANGE_ATTRACTOR, VizMode.POCKET_LED ->
                            "PCM-derived transient/envelope where populated"
                        VizMode.ODYSSEY -> "PCM-derived beat/envelope"
                        VizMode.SLIPSTREAM -> "beat envelope plus direct PCM array"
                        else -> "unavailable"
                    }
                    if (diagnosticsActive) DiagnosticsSession.recordRendererInput(mapOf(
                        "analysisFrameId" to input.analysisFrameId.toString(),
                        "sampleStartId" to input.sampleStartId.toString(),
                        "sampleEndId" to input.sampleEndId.toString(),
                        "captureSource" to input.sourceName,
                        "sourceImplementation" to input.inputImplementation,
                        "preset" to sceneMode.name,
                        "consumptionClass" to if (readsPcmArray) "Both PCM and FFT-derived data" else "FFT-derived data only",
                        "directPcmSamplesReadByPreset" to readsPcmArray.toString(),
                        "fftDerivedValuesReadByPreset" to "true",
                        "pcmDerivedFeatures" to pcmDerivedFeatures,
                        "inputFrameOrSampleRangeId" to "${input.analysisFrameId}:${input.sampleStartId}-${input.sampleEndId}",
                        "effectiveFftSize" to (input.effectiveFftSize?.toString() ?: "unavailable"),
                        "requestedFftSize" to input.requestedFftSize.toString(),
                        "sensitivity" to input.sensitivity.toString(),
                        "appliedSensitivity" to input.sensitivity.toString(),
                        "channelFormat" to "${input.inputChannels}/${input.channelMask}/${input.encoding}",
                        "sampleRateHz" to input.sampleRateHz.toString(),
                        "pcmRawOrProcessed" to input.pcmRawOrProcessed,
                        "pcmDownmixedOrResampled" to input.channelConversion,
                        "downmixed" to (input.inputChannels > 1 && input.channelConversion.contains("averaged")).toString(),
                        "resampled" to "false",
                        "fallback" to input.inputFallback,
                        "silenceSubstitution" to (
                            input.analysisFrameId == 0L || (stereo == null && input.pcm.isEmpty()) ||
                                input.inputFallback == "zero-valued idle frame"
                            ).toString(),
                        "inputChannels" to input.inputChannels.toString(),
                        "channelConversion" to input.channelConversion,
                        "low" to audio.low.toString(),
                        "mid" to audio.mid.toString(),
                        "high" to audio.high.toString(),
                        "intensity" to audio.intensity.toString(),
                        "beat" to audio.beat.toString(),
                        "beatCount" to audio.beatCount.toString(),
                        "pcmTransient" to audio.pcmTransient.toString(),
                        "independentStereoRendering" to (stereo != null).toString(),
                        "leftRenderedLevel" to (stereo?.left?.let { it.spectrum?.maxOrNull() ?: it.intensity }?.toString() ?: "unavailable"),
                        "rightRenderedLevel" to (stereo?.right?.let { it.spectrum?.maxOrNull() ?: it.intensity }?.toString() ?: "unavailable"),
                        "leftRenderedTransient" to (stereo?.left?.pcmTransient?.toString() ?: "unavailable"),
                        "rightRenderedTransient" to (stereo?.right?.pcmTransient?.toString() ?: "unavailable"),
                        "leftRenderedBeat" to (stereo?.left?.beat?.toString() ?: "unavailable"),
                        "rightRenderedBeat" to (stereo?.right?.beat?.toString() ?: "unavailable"),
                        "inputReused" to (input.analysisFrameId == lastConsumedFrameId).toString(),
                    ))
                    lastConsumedFrameId = input.analysisFrameId
                    scene.draw(audio, timeSec, 1f)
                    if (usePost && hdrEnabled) {
                        val bloomEnabled = glowIntensity > 0f && !scene.bypassPostProcessing
                        val punch = if (sceneMode.usesVeloBeatPulse) scenePunch else 0f
                        postProcessor.present(
                            bloomIntensity = if (bloomEnabled) (1f + punch * 1.8f) * glowIntensity else 0f,
                            exposure = 1f + punch * 0.3f,
                            hueShift = 0f,
                            saturation = VELO_MONO_SATURATION,
                            tintR = VELO_MONO_TINT_R,
                            tintG = VELO_MONO_TINT_G,
                            tintB = VELO_MONO_TINT_B,
                        )
                    } else if (usePost) {
                        val isVeloMode = mode?.usesVeloRenderer == true
                        val useBeatProfile = mode?.usesVeloBeatPulse == true
                        val punch = if (useBeatProfile) scenePunch else 0f
                        val bloomIntensity = if (isVeloMode && useBeatProfile) {
                            1f + punch * 2.2f
                        } else if (isVeloMode) {
                            1f + input.intensity * 1.8f
                        } else {
                            1.30f + 1.05f * input.intensity
                        }
                        postProcessor.present(
                            bloomIntensity,
                            if (isVeloMode && useBeatProfile) 1f + punch * 0.35f else 1.04f + 0.14f * input.intensity,
                            0f,
                            if (isVeloMode) VELO_MONO_SATURATION else 1.10f,
                            if (isVeloMode) VELO_MONO_TINT_R else 1f,
                            if (isVeloMode) VELO_MONO_TINT_G else 1f,
                            if (isVeloMode) VELO_MONO_TINT_B else 1f,
                        )
                    }
                    if (BuildConfig.DEBUG) {
                        VeloRenderMetrics.rendered(sceneMode, input.filePlaybackSample, input.effectiveFftSize, audio)
                    }
                }
                if (!reportedFrame) {
                    val error = GLES20.glGetError()
                    check(error == GLES20.GL_NO_ERROR) { "OpenGL error 0x${error.toString(16)}" }
                    reportedFrame = true
                    Log.i("LumenParticles", "$label rendered its first frame")
                }
                health.drawn(mode?.name ?: "INTRO")
                renderedFrames++
                val hdrSession = DiagnosticsSession.activeSessionId()
                if (hdrSession != null && (hdrSession != reportedHdrSession || glow != reportedHdrGlow)) {
                    val observedGlow = glow
                    DiagnosticsSession.reportHdrOutput(mapOf(
                        "preset" to (mode?.name ?: "INTRO"),
                        "renderer" to "velo-opengl",
                        "requested" to hdrEnabled.toString(),
                        "format" to hdrFormat,
                        "wideBufferSelected" to (hdrFormat == "FP16" || hdrFormat == "RGBA1010102").toString(),
                        "surfaceColorSpace" to "driver_default",
                        "graphicsApi" to "OpenGL ES 3 via GLSurfaceView and EGL",
                        "hdrMode" to when {
                            !hdrEnabled -> "SDR"
                            hdrFormat == "FP16" || hdrFormat == "RGBA1010102" -> "Android HDR request + driver-default wide EGL surface"
                            hdrFormat == "RGBA8888_SDR" -> "Android HDR request + 8-bit SDR EGL fallback"
                            else -> "Android HDR request + unclassified EGL surface"
                        },
                        "glow" to if (hdrEnabled) observedGlow.name else "lumen_sdr",
                    ))
                    reportedHdrSession = hdrSession
                    reportedHdrGlow = observedGlow
                }
                if (diagnosticsActive) {
                    DiagnosticsSession.recordRender(
                        input.analysisFrameId, mode?.name ?: "INTRO", "velo-opengl",
                        renderStartNs, System.nanoTime() - renderStartNs,
                        width, height, input.intensity, renderedFrames,
                    )
                }
            }
        }

        private fun drawIntro(intro: IntroLogoScene, elapsed: Float) {
            val ignite = 1.1f
            val shatter = 2.1f
            val raw = (elapsed / ignite).coerceIn(0f, 1f)
            val inv = 1f - raw
            val disperse = ((elapsed - shatter) / 1.2f).coerceIn(0f, 1f)
            val hold = if (elapsed < ignite) 0f else 1f - disperse
            val intensity = when {
                elapsed < ignite -> raw
                elapsed < shatter -> 1f + 0.10f * sin(elapsed * 3f)
                else -> (1f - disperse) * (1f + 0.7f * exp(-disperse * 5f))
            }
            intro.draw(1f - inv * inv * inv, hold, disperse, intensity, elapsed)
        }

        private inline fun renderSafely(draw: () -> Unit) {
            try {
                draw()
            } catch (error: RuntimeException) {
                ready = false
                Log.e("LumenParticles", "$label rendering failed", error)
                DiagnosticsSession.event("renderer_error", mapOf(
                    "preset" to (mode?.name ?: "INTRO"),
                    "renderer" to "velo-opengl",
                    "error" to (error.message ?: error.javaClass.simpleName),
                ))
                post { onFailure() }
            }
        }
    }
}
