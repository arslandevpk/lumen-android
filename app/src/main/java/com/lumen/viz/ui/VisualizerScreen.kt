package com.lumen.viz.ui

import com.lumen.viz.diagnostics.LumenCapture
import com.lumen.viz.diagnostics.PresetMetrics
import com.lumen.viz.BuildConfig
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import android.view.HapticFeedbackConstants
import androidx.compose.ui.platform.LocalView
import com.lumen.viz.audio.AudioResponse
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumen.viz.audio.AudioEngine
import com.lumen.viz.audio.Frame
import com.lumen.viz.diagnostics.DiagnosticsSession
import com.lumen.viz.diagnostics.DiagnosticsState
import com.lumen.viz.model.AudioSource
import com.lumen.viz.model.Themes
import com.lumen.viz.model.VizMode
import com.lumen.viz.model.VizTheme
import com.lumen.viz.ui.VulkanAudioBridge
import com.lumen.viz.ui.VulkanPreset
import com.lumen.viz.ui.VulkanRenderState
import com.lumen.viz.ui.VulkanVisualizerView
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val BG = Color.Black
private val SURFACE: Color @Composable get() = if (androidx.compose.foundation.isSystemInDarkTheme()) Color.Black else Color(0xFA101216)
private val FG = Color(0xFFFFFFFF)
private val MUTED = Color(0xFFA6ADB9)
private val SUBTLE = Color(0xFF89929E)
private val ACCENT = Color(0xFF78E9CA)
private val DANGER = Color(0xFFFF6B5A)
private val BORDER: Color @Composable get() = if (androidx.compose.foundation.isSystemInDarkTheme()) Color(0x55FFFFFF) else Color(0x1EFFFFFF)

private val DISPLAY = FontFamily.Serif
private val BODY = FontFamily.SansSerif

@Composable
fun VisualizerScreen(
    engine: AudioEngine,
    error: String?,
    selected: AudioSource,
    fileName: String?,
    fullscreen: Boolean,
    fftSize: Int,
    onSource: (AudioSource) -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Float) -> Unit,
    onFullscreen: () -> Unit,
    onDisplayRate: (Float, Boolean) -> Unit,
    hdrEnabled: Boolean,
    hdrAvailable: Boolean,
    hdrWideGamut: Boolean,
    hdrGlow: HdrGlow,
    onHdrGlow: (HdrGlow) -> Unit,
    onHdrToggle: () -> Unit,
    onExportCaptureDiagnostics: () -> Unit,
    onFftSize: (Int) -> Unit,
    onDiagnosticsToggle: (Boolean, Map<String, String>, Boolean) -> Unit,
    onShareDiagnostics: () -> Unit,
    onSaveDiagnostics: () -> Unit,
) {
    val library: PresetLibrary = androidx.lifecycle.viewmodel.compose.viewModel()
    val active = library.current
    val mode = active.mode
    val manualColors = !mode.usesVeloRenderer && mode != VizMode.REFLECTIONS
    val presetTag = if (active.file == null) active.id else "IMPORTED_MILK"
    val currentTag by rememberUpdatedState(presetTag)
    val vulkanAudioBridge = remember { VulkanAudioBridge() }
    var vulkanError by remember { mutableStateOf<String?>(null) }
    var themeId by rememberSaveable { mutableStateOf("seafoam") }
    var lowC by rememberSaveable { mutableStateOf(0xFF00E5FF.toInt()) }
    var midC by rememberSaveable { mutableStateOf(0xFFFF2BD6.toInt()) }
    var highC by rememberSaveable { mutableStateOf(0xFFFFE14D.toInt()) }
    var band by rememberSaveable { mutableStateOf(0) }
    var sensitivityStep by rememberSaveable { mutableStateOf(AudioResponse.NEUTRAL) }
    val sliderView = LocalView.current
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val sentrySession = remember(owner) { ManualSentrySession() }
    var captureMenu by rememberSaveable { mutableStateOf(false) }
    var showFft by remember { mutableStateOf(false) }
    var confirmExynosHdr by remember { mutableStateOf(false) }
    var wheelOpen by rememberSaveable { mutableStateOf(false) }

    var intro by rememberSaveable { mutableStateOf(true) }
    var introElapsedMs by remember { mutableStateOf(0L) }
    var activity by remember { mutableStateOf(0) }
    var chrome by remember { mutableStateOf(true) }
    var pinned by remember { mutableStateOf<Boolean?>(null) }
    var fullscreenToolbar by remember(fullscreen) { mutableStateOf(true) }
    var sensitivityDragging by remember(fullscreen) { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var time by remember { mutableStateOf(0 to 0) }
    var frame by remember {
        mutableStateOf(Frame(FloatArray(AudioEngine.BARS), FloatArray(AudioEngine.WAVE)))
    }
    var includeCapturedAudio by rememberSaveable { mutableStateOf(false) }
    val sensNow by rememberUpdatedState(AudioResponse.gain(sensitivityStep.toFloat()))
    val modeNow by rememberUpdatedState(mode)
    val routeVulkan = mode.usesVulkanRenderer
    androidx.compose.runtime.DisposableEffect(engine, routeVulkan, vulkanAudioBridge) {
        if (routeVulkan) engine.setVulkanSink(vulkanAudioBridge)
        onDispose { if (routeVulkan) engine.setVulkanSink(null) }
    }
    androidx.compose.runtime.SideEffect {
        // Preserve the entire +/-6 dB slider range. Neutral is encoded as 0.5.
        vulkanAudioBridge.setIntensity(sensNow * 0.5f)
    }
    val diagnostics by DiagnosticsSession.status.collectAsState()
    val metrics = remember(active.id, selected, intro, owner) {
        val (backend, key) = when {
            mode.usesVulkanRenderer -> "vulkan" to mode.vulkanPreset().nativeId
            mode.usesVeloRenderer -> "opengl" to mode.name
            mode == VizMode.REFLECTIONS -> "projectm" to presetTag
            else -> "canvas" to mode.name
        }
        PresetMetrics(presetTag, active.category, selected.name, backend, key)
    }
    androidx.compose.runtime.DisposableEffect(owner, metrics, sentrySession.tracing,
        sentrySession.replay, diagnostics.state) {
        fun begin() {
            if (intro || PresetMetrics.current === metrics) return
            PresetMetrics.current = metrics
            sentrySession.selection(presetTag, selected.name)
        }
        fun end() {
            if (PresetMetrics.current !== metrics) return
            PresetMetrics.current = null
            metrics.drain()?.let { values ->
                sentrySession.annotate(values)
                LumenCapture.event("session_summary", values)
            }
            sentrySession.finishInterval()
        }
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> begin()
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    end()
                    sentrySession.stop()
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            end()
        }
    }
    androidx.compose.runtime.DisposableEffect(sentrySession) {
        onDispose { sentrySession.stop() }
    }
    LaunchedEffect(metrics) {
        while (true) {
            kotlinx.coroutines.delay(60_000L)
            if (PresetMetrics.current === metrics) metrics.drain()?.let { values ->
                sentrySession.annotate(values)
                LumenCapture.event("session_summary", values)
                sentrySession.selection(presetTag, selected.name)
            }
        }
    }
    LaunchedEffect(diagnostics.state, active.id, intro, hdrEnabled) {
        if (DiagnosticsSession.isActive() && !intro && !mode.usesVeloRenderer && !mode.usesVulkanRenderer) {
            val projectM = mode == VizMode.REFLECTIONS
            DiagnosticsSession.reportHdrOutput(mapOf(
                "preset" to presetTag,
                "renderer" to if (projectM) "projectm" else "compose-canvas",
                "requested" to hdrEnabled.toString(),
                "format" to "renderer_default_unmeasured",
                "wideBufferSelected" to "unmeasured",
            ))
        }
    }

    var frameTimeMs by remember { mutableStateOf(0L) }

    val theme: VizTheme = if (themeId == "custom") {
        Themes.custom(Color(lowC), Color(midC), Color(highC))
    } else {
        Themes.byId(themeId) ?: Themes.seafoam
    }

    LaunchedEffect(activity) {
        chrome = true
        delay(3200)
        chrome = false
    }
    LaunchedEffect(fullscreen, fullscreenToolbar, activity, showFft, sensitivityDragging) {
        if (fullscreen && fullscreenToolbar && !showFft && !sensitivityDragging) {
            delay(8000)
            fullscreenToolbar = false
        }
    }
    val lockVeloRefreshRate = mode.usesVeloRenderer || mode.usesVulkanRenderer
    val displayRate = when {
        mode.usesVeloRenderer || mode.usesVulkanRenderer -> 120f
        !intro && mode == VizMode.REFLECTIONS -> 120f
        else -> 90f
    }
    LaunchedEffect(intro, library.open, captureMenu, showFft, confirmExynosHdr, fullscreen) {
        LumenCapture.screenChanged(when {
            library.open -> "presets"
            captureMenu -> "logcat"
            confirmExynosHdr -> "hdr_confirmation"
            showFft -> "settings"
            intro -> "intro"
            fullscreen -> "fullscreen"
            else -> "visualizer"
        })
    }
    LaunchedEffect(themeId) {
        LumenCapture.event("theme_selected", mapOf("theme" to themeId))
    }
    LaunchedEffect(error) {
        if (error != null) LumenCapture.event("visualizer_status_error", warning = true)
    }
    LaunchedEffect(active.id, selected, intro) {
        if (!intro) LumenCapture.selection(presetTag, selected.name, active.category)
    }
    LaunchedEffect(diagnostics.state) {
        LumenCapture.event("diagnostic_session", mapOf("state" to diagnostics.state.name),
            failure = diagnostics.state == DiagnosticsState.FAILED)
    }
    LaunchedEffect(fftSize, hdrEnabled, fullscreen, displayRate) {
        LumenCapture.event("display_settings", mapOf("fft_requested" to fftSize.toString(),
            "hdr" to hdrEnabled.toString(), "fullscreen" to fullscreen.toString(),
            "requested_hz" to displayRate.toString()))
    }
    LaunchedEffect(displayRate, lockVeloRefreshRate) {
        onDisplayRate(displayRate, lockVeloRefreshRate)
    }
    LaunchedEffect(intro) {
        if (intro) {
            val start = withFrameMillis { it }
            while (introElapsedMs < LUMEN_INTRO_MS) {
                withFrameMillis { introElapsedMs = it - start }
            }
            intro = false
            activity++
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            withFrameMillis { frameMs ->
                frameTimeMs = frameMs
                frame = engine.frame(
                    frameMs,
                    sensNow,
                    modeNow == VizMode.REFLECTIONS ||
                        modeNow.usesVeloRenderer,
                    stereoAnalysis = when (modeNow) {
                        VizMode.CHROMATIC_DOTS, VizMode.POCKET_LED -> AudioEngine.StereoAnalysis.BANDS
                        else -> AudioEngine.StereoAnalysis.NONE
                    },
                )
                PresetMetrics.current?.analysis(System.nanoTime(), frame.sampleCapturedAtNs,
                    frame.sampleEndId, frame.sampleRateHz, frame.effectiveFftSize ?: 0,
                    sensNow, frame.intensity)
                if (DiagnosticsSession.isActive()) DiagnosticsSession.recordAnalysis(
                    frame,
                    currentTag,
                    mapOf("theme" to themeId, "fullscreen" to fullscreen.toString()),
                )
                playing = engine.isPlaying()
                val (p, d) = engine.position()
                time = p to d
                progress = if (d > 0) p.toFloat() / d else 0f
            }
        }
    }

    PresetMenu(library, intro)
    val showChrome = if (fullscreen) fullscreenToolbar else pinned ?: (chrome || error != null)
    val showChromeNow by rememberUpdatedState(showChrome)

    Box(
        Modifier
            .fillMaxSize()
            .background(BG)
            .pointerInput(fullscreen) {
                detectTapGestures(onTap = {
                    intro = false
                    if (fullscreen) {
                        fullscreenToolbar = !showChromeNow
                    } else {
                        pinned = !showChromeNow
                    }
                })
            }
    ) {
        // Render at the available viewport size in both display modes.
        androidx.compose.runtime.SideEffect {
            RenderMix.current = theme.takeIf { manualColors && it in Themes.mixes }
        }
        val visualizerModifier = Modifier.fillMaxSize()
        when {
            intro -> LumenIntro(introElapsedMs, Modifier.fillMaxSize())
            mode == VizMode.REFLECTIONS -> androidx.compose.runtime.key(active.id) {
                MilkdropVisualizer(frame.milkdropAudio, visualizerModifier, active) {
                    library.loaded(active.id, it)
                }
            }
            mode.usesVeloRenderer -> VeloParticleVisualizer(mode, frame, frameTimeMs, visualizerModifier, hdrEnabled, hdrGlow)
            mode.usesVulkanRenderer -> VulkanVisualizerView(
                modifier = visualizerModifier,
                preset = mode.vulkanPreset(),
                audioBridge = vulkanAudioBridge,
                onRenderStateChanged = { state ->
                    vulkanError = when (state) {
                        is VulkanRenderState.Failed ->
                            "${state.preset?.displayName ?: mode.label}: ${state.message}"
                        else -> null
                    }
                },
            )
            else -> VisualizerCanvas(frame, mode, theme, visualizerModifier)
        }

        if (!fullscreen) {
            Box(
                Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .windowInsetsTopHeight(WindowInsets.statusBars).background(BG),
            )
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .windowInsetsBottomHeight(WindowInsets.navigationBars).background(BG),
            )
        }

        AnimatedVisibility(
            visible = showChrome && !intro,
            modifier = Modifier.align(Alignment.TopStart),
            enter = fadeIn(), exit = fadeOut(),
        ) {
            Box(Modifier.statusBarsPadding().padding(16.dp).size(104.dp, 36.dp)
                .clip(RoundedCornerShape(16.dp)).background(SURFACE)
                .border(1.dp, BORDER, RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
                Text(
                    when (selected) {
                        AudioSource.MIC -> "Mic"
                        AudioSource.FILE -> "Track"
                        AudioSource.INTERNAL -> "Internal"
                        AudioSource.DEMO -> "Idle"
                    },
                    color = MUTED, fontFamily = BODY, fontSize = 12.sp,
                )
            }
        }

        AnimatedVisibility(
            visible = showChrome && !intro,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(), exit = fadeOut(),
        ) {
            fun bandInt(i: Int): Int = when (i) { 0 -> lowC; 1 -> midC; else -> highC }

            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(top = 48.dp, start = 12.dp, end = 12.dp, bottom = 12.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(SURFACE)
                    .border(1.dp, Brush.verticalGradient(listOf(BORDER, Color(0x12FFFFFF), BORDER)), RoundedCornerShape(24.dp))
                    .pointerInput(Unit) { detectTapGestures { } }
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                error?.let {
                    Text(it, color = DANGER, fontFamily = BODY, fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
                vulkanError?.let {
                    Text(it, color = DANGER, fontFamily = BODY, fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }

                if (selected == AudioSource.FILE && fileName != null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(fileName, color = MUTED, fontFamily = BODY, fontSize = 12.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text("${fmt(time.first)} / ${fmt(time.second)}", color = SUBTLE,
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                    Slider(
                        value = progress, onValueChange = onSeek,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        colors = SliderDefaults.colors(thumbColor = FG, activeTrackColor = ACCENT,
                            inactiveTrackColor = FG.copy(alpha = 0.12f)),
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(Icons.Filled.Mic, "Use microphone", active = selected == AudioSource.MIC) {
                        onSource(AudioSource.MIC)
                    }
                    IconButton(Icons.Filled.FileUpload, "Upload a track", active = selected == AudioSource.FILE) {
                        onSource(AudioSource.FILE)
                    }
                    IconButton(Icons.Filled.Speaker, "Internal audio", active = selected == AudioSource.INTERNAL) {
                        onSource(AudioSource.INTERNAL)
                    }
                    IconButton(
                        if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        if (playing) "Pause" else "Play",
                        enabled = selected == AudioSource.FILE && fileName != null,
                    ) { onPlayPause() }
                    IconButton(Icons.Filled.Tune, "Settings") { showFft = true }
                }

                PresetControls(library)

                if (manualColors && themeId == "custom" && wheelOpen) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ColorWheel(
                            color = Color(bandInt(band)),
                            onPick = { c ->
                                val v = c.toArgb()
                                when (band) { 0 -> lowC = v; 1 -> midC = v; else -> highC = v }
                                DiagnosticsSession.event("theme_color_changed", mapOf(
                                    "theme" to "custom",
                                    "band" to listOf("low", "mid", "high")[band],
                                    "argb" to v.toUInt().toString(16),
                                ))
                            },
                            onClose = { wheelOpen = false },
                            modifier = Modifier.size(132.dp),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("Lows", "Mids", "Highs").forEachIndexed { i, label ->
                                Row(
                                    Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (band == i) SURFACE else Color.Transparent)
                                        .border(1.dp, if (band == i) BORDER else Color.Transparent,
                                            RoundedCornerShape(8.dp))
                                        .clickable(role = Role.Button) { band = i }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(Modifier.size(14.dp).clip(CircleShape).background(Color(bandInt(i))))
                                    Text(label, color = FG, fontFamily = BODY, fontSize = 14.sp)
                                }
                            }
                        }
                    }
                }

                androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val enabled = manualColors
                    val diameter = ((maxWidth - 36.dp) / 10f).coerceAtMost(32.dp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        (Themes.all + listOf<VizTheme?>(null)).forEach { t ->
                            val id = t?.id ?: "custom"
                            val chosen = enabled && themeId == id
                            val paint = when {
                                !enabled -> Brush.horizontalGradient(listOf(Color.DarkGray, Color.DarkGray))
                                t == null -> Brush.sweepGradient(listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red))
                                t in Themes.mixes -> Brush.horizontalGradient(0f to t.stops.first(), 0.47f to t.stops.first(), 0.53f to t.stops.last(), 1f to t.stops.last())
                                else -> Brush.linearGradient(listOf(t.stops[1], t.stops[1]))
                            }
                            Box(Modifier.size(if (t == null) diameter + 4.dp else diameter).clip(CircleShape).background(paint)
                                .border(if (chosen) 2.dp else 1.dp, if (chosen) FG else Color(0x33FFFFFF), CircleShape)
                                .clickable(enabled = enabled, role = Role.Button, onClickLabel = t?.name ?: "Colour wheel") {
                                    wheelOpen = t == null && (themeId != id || !wheelOpen)
                                    themeId = id
                                    DiagnosticsSession.event("theme_changed", mapOf("theme" to id))
                                })
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Slider(
                            value = sensitivityStep.toFloat(),
                            onValueChange = { value ->
                                val step = value.roundToInt()
                                if (step != sensitivityStep) {
                                    val previousStep = sensitivityStep
                                    sensitivityStep = step
                                    sensitivityDragging = true
                                    DiagnosticsSession.event("sensitivity_requested", mapOf(
                                        "previousStep" to previousStep.toString(),
                                        "requestedStep" to step.toString(),
                                        "appliedGain" to AudioResponse.gain(step.toFloat()).toString(),
                                        "units" to "AudioResponse gain multiplier",
                                    ))
                                    sliderView.performHapticFeedback(if (android.os.Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.LONG_PRESS)
                                }
                            },
                            onValueChangeFinished = {
                                sliderView.performHapticFeedback(if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.LONG_PRESS)
                                LumenCapture.event("sensitivity_changed", mapOf(
                                    "step" to sensitivityStep.toString(),
                                    "gain_x100" to (sensNow * 100).toInt().toString()))
                                sensitivityDragging = false
                                if (fullscreen) activity++
                            },
                            valueRange = 0f..AudioResponse.STEPS.toFloat(),
                            steps = AudioResponse.STEPS - 1,
                            modifier = Modifier.weight(1f)
                                .semantics { contentDescription = "Sensitivity" },
                            colors = SliderDefaults.colors(thumbColor = FG, activeTrackColor = ACCENT,
                                inactiveTrackColor = FG.copy(alpha = 0.12f)),
                        )
                        IconButton(
                            if (fullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                            if (fullscreen) "Exit fullscreen" else "Enter fullscreen",
                        ) { onFullscreen() }
                    }
                }
            }
        }

        val recording = diagnostics.state == DiagnosticsState.RECORDING ||
            sentrySession.replay || sentrySession.tracing
        val saving = diagnostics.state == DiagnosticsState.SAVING
        if (!intro && (showChrome || recording || saving)) {
            Box(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(16.dp)
                .size(104.dp, 36.dp).clip(RoundedCornerShape(16.dp))
                .background(if (recording) Color(0xFF183D35) else SURFACE)
                .border(1.dp, if (recording) ACCENT else BORDER, RoundedCornerShape(16.dp))
                .semantics { stateDescription = if (recording) "Recording" else "Not recording" }
                .clickable(role = Role.Button) { captureMenu = true },
                contentAlignment = Alignment.Center) {
                Text("Logcat", color = if (recording) ACCENT else MUTED, fontFamily = BODY, fontSize = 12.sp)
            }
        }

        if (captureMenu) {
            AlertDialog(
                onDismissRequest = { captureMenu = false },
                containerColor = SURFACE,
                title = { Text("Logcat", color = FG) },
                text = {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Include captured audio", color = FG, fontFamily = BODY, fontSize = 13.sp)
                                Text("Save a WAV file in the session archive.", color = SUBTLE, fontFamily = BODY, fontSize = 12.sp)
                            }
                            Switch(
                                checked = includeCapturedAudio,
                                enabled = diagnostics.state !in setOf(
                                    DiagnosticsState.PERMISSION_PENDING,
                                    DiagnosticsState.RECORDING,
                                    DiagnosticsState.SAVING,
                                ),
                                onCheckedChange = { includeCapturedAudio = it },
                            )
                        }

                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Record diagnostics", color = FG, fontFamily = BODY, fontSize = 14.sp)
                                Text(
                                    "Video captures the full display, including other apps if Lumen is backgrounded.",
                                    color = SUBTLE, fontFamily = BODY, fontSize = 12.sp,
                                )
                                val statusText = diagnostics.message ?: when (diagnostics.state) {
                                    DiagnosticsState.IDLE -> "Off"
                                    DiagnosticsState.PERMISSION_PENDING -> "Permission pending"
                                    DiagnosticsState.RECORDING -> "Recording session"
                                    DiagnosticsState.SAVING -> "Saving session archive"
                                    DiagnosticsState.SAVED -> diagnostics.export?.name ?: "Session saved"
                                    DiagnosticsState.FAILED -> "Recording failed"
                                }
                                Text(statusText, color = MUTED, fontFamily = BODY, fontSize = 12.sp,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Switch(
                                checked = diagnostics.state == DiagnosticsState.PERMISSION_PENDING ||
                                    diagnostics.state == DiagnosticsState.RECORDING ||
                                    diagnostics.state == DiagnosticsState.SAVING,
                                enabled = diagnostics.state != DiagnosticsState.SAVING,
                                onCheckedChange = { enabled ->
                                    val initial = mapOf(
                                        "audioSource" to selected.name,
                                        "preset" to presetTag,
                                        "theme" to themeId,
                                        "fftSizeRequested" to fftSize.toString(),
                                        "sensitivityStep" to sensitivityStep.toString(),
                                        "sensitivityGain" to sensNow.toString(),
                                        "sensitivityUnits" to "AudioResponse gain multiplier",
                                        "includeCapturedAudio" to includeCapturedAudio.toString(),
                                        "fullscreen" to fullscreen.toString(),
                                        "displayRateRequestedHz" to displayRate.toString(),
                                        "renderer" to when {
                                            mode == VizMode.REFLECTIONS -> "native-projectm-opengl"
                                            mode.usesVeloRenderer -> "velo-opengl"
                                            mode.usesVulkanRenderer -> "vulkan-vulkan"
                                            else -> "compose-canvas"
                                        },
                                    )
                                    onDiagnosticsToggle(enabled, initial, includeCapturedAudio)
                                    if (enabled) captureMenu = false
                                },
                            )
                        }


                        if (diagnostics.state == DiagnosticsState.SAVED) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = onShareDiagnostics) { Text("Share", color = ACCENT) }
                                TextButton(onClick = onSaveDiagnostics) { Text("Save", color = ACCENT) }
                            }
                        }
                        androidx.compose.material3.HorizontalDivider(color = BORDER)
                        Text("Sentry", color = FG, fontSize = 15.sp)
                        Text("Sends masked screen replay or performance timings to Sentry. No audio. Stops in background.",
                            color = MUTED, fontSize = 12.sp)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Session replay", Modifier.weight(1f), color = FG)
                            Switch(checked = sentrySession.replay, onCheckedChange = sentrySession::setReplayEnabled,
                                enabled = android.os.Build.VERSION.SDK_INT >= 26)
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Performance tracing", Modifier.weight(1f), color = FG)
                            Switch(checked = sentrySession.tracing, onCheckedChange = sentrySession::setTracingEnabled)
                        }
                        sentrySession.error?.let { Text(it, color = MUTED, fontSize = 12.sp) }
                        androidx.compose.material3.HorizontalDivider(color = BORDER)
                        Text("Bitdrift", color = FG, fontSize = 15.sp)
                        Text(LumenCapture.captureStatus,
                            color = MUTED, fontSize = 12.sp)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = {
                                val available = LumenCapture.isBitdriftStarted()
                                LumenCapture.event("lumen_issue_marker", metrics.snapshot() + mapOf(
                                    "fft_requested" to fftSize.toString(),
                                    "gain_x100" to (sensNow * 100).toInt().toString(),
                                    "signal_pct" to (frame.intensity * 100).toInt().toString(),
                                    "sample_rate" to frame.sampleRateHz.toString()
                                ), warning = true)
                                android.widget.Toast.makeText(sliderView.context,
                                    if (available) "Issue marked" else "Issue marked · Bitdrift unavailable",
                                    android.widget.Toast.LENGTH_SHORT).show()
                            }) { Text("Mark issue", color = ACCENT) }
                            TextButton(onClick = {
                                val context = sliderView.context
                                val url = LumenCapture.sessionUrl()
                                val opened = url != null && url.startsWith("https://") && runCatching {
                                    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse(url)))
                                }.isSuccess
                                if (!opened) android.widget.Toast.makeText(context, "Session link unavailable",
                                    android.widget.Toast.LENGTH_SHORT).show()
                            }) { Text("Open session", color = ACCENT) }
                        }
                        if (BuildConfig.DEBUG) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = onExportCaptureDiagnostics) {
                                    Text("Export capture diagnostics", color = MUTED, fontFamily = BODY, fontSize = 12.sp)
                                }
                            }
                        }

                    }
                },
                confirmButton = {
                    TextButton(onClick = { captureMenu = false }) { Text("Done", color = ACCENT) }
                },
            )
        }

        if (confirmExynosHdr) {
            AlertDialog(
                onDismissRequest = { confirmExynosHdr = false },
                containerColor = SURFACE,
                title = { Text("Enable HDR?") },
                text = { Text("HDR output has caused flashing on some Exynos phones.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmExynosHdr = false
                        onHdrToggle()
                    }) { Text("Enable HDR") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmExynosHdr = false }) { Text("Cancel") }
                },
            )
        }

        if (showFft && !confirmExynosHdr) {
            val idx = AudioEngine.FFT_OPTIONS.indexOf(fftSize).coerceAtLeast(0)
            AlertDialog(
                onDismissRequest = { showFft = false },
                confirmButton = {
                    TextButton(onClick = { showFft = false }) { Text("Done", color = ACCENT) }
                },
                title = {
                    val dialogWindow = (LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
                    SideEffect {
                        dialogWindow?.colorMode = if (hdrEnabled && hdrWideGamut) {
                            android.content.pm.ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
                        } else android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Settings", color = FG, fontFamily = BODY)
                        val labelColor = if (hdrEnabled && hdrWideGamut) {
                            Color(0f, 0.85f, 0.72f, colorSpace = androidx.compose.ui.graphics.colorspace.ColorSpaces.DisplayP3)
                        } else if (hdrEnabled) ACCENT else Color.White
                        TextButton(onClick = {
                            val hardware = android.os.Build.HARDWARE.lowercase()
                            val exynos = android.os.Build.SOC_MANUFACTURER.equals("Samsung", ignoreCase = true) ||
                                hardware.contains("exynos") || hardware.startsWith("s5e")
                            if (!hdrEnabled && exynos) confirmExynosHdr = true else onHdrToggle()
                        }, enabled = hdrAvailable) {
                            Text(if (hdrAvailable) "HDR" else "HDR unavailable",
                                color = if (hdrAvailable) labelColor else MUTED, fontFamily = BODY)
                        }
                    }
                },
                text = {
                    Column {
                        PresetPlaybackSettings(library)
                        Text("FFT size", color = FG, fontFamily = BODY)
                        if (hdrEnabled) {
                            Text("Glow", color = FG, fontFamily = BODY)
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                                HdrGlow.entries.forEach { strength ->
                                    TextButton(onClick = { onHdrGlow(strength) }) {
                                        Text(strength.label, color = if (hdrGlow == strength) ACCENT else MUTED)
                                    }
                                }
                            }
                        }
                        val actual = frame.effectiveFftSize
                        Text("${actual ?: fftSize}", color = ACCENT,
                            fontFamily = FontFamily.Monospace, fontSize = 22.sp)
                        if (actual != null && actual < fftSize) {
                            Text(
                                "$fftSize requested. This source currently supplies fewer samples.",
                                color = MUTED,
                                fontFamily = BODY,
                                fontSize = 12.sp,
                            )
                        }
                        Slider(
                            value = idx.toFloat(),
                            onValueChange = { v ->
                                val requested = AudioEngine.FFT_OPTIONS[v.roundToInt().coerceIn(0, 2)]
                                DiagnosticsSession.event("fft_size_requested", mapOf(
                                    "requested" to requested.toString(),
                                    "previousRequested" to fftSize.toString(),
                                ))
                                onFftSize(requested)
                            },
                            valueRange = 0f..2f, steps = 1,
                            modifier = Modifier.semantics { contentDescription = "FFT window" },
                            colors = SliderDefaults.colors(thumbColor = FG, activeTrackColor = ACCENT,
                                inactiveTrackColor = FG.copy(alpha = 0.12f)),
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            AudioEngine.FFT_OPTIONS.forEach {
                                Text("$it", color = MUTED, fontFamily = BODY, fontSize = 12.sp)
                            }
                        }
                    }
                },
                containerColor = SURFACE,
            )
        }
    }
}

@Composable
private fun IconButton(icon: ImageVector, label: String, active: Boolean = false,
                       enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(12.dp))
            .background(if (active) ACCENT.copy(alpha = 0.16f) else Color.Transparent)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = label,
            tint = when { !enabled -> FG.copy(alpha = 0.3f); active -> ACCENT; else -> FG.copy(alpha = 0.85f) },
            modifier = Modifier.size(20.dp))
    }
}

internal fun modeIcon(m: VizMode): ImageVector = when (m) {
    VizMode.BARS -> Icons.Filled.GraphicEq
    VizMode.ORBIT -> Icons.Filled.RadioButtonChecked
    VizMode.PULSE -> Icons.Filled.Sensors
    VizMode.WAVE -> Icons.Filled.Waves
    VizMode.MIRROR -> Icons.Filled.Equalizer
    VizMode.DOTS -> Icons.Filled.GridOn
    VizMode.RIBBON -> Icons.Filled.Waves
    VizMode.PRISM -> Icons.Filled.Sensors
    VizMode.STARFIELD -> Icons.Filled.Sensors
    VizMode.REFLECTIONS -> Icons.Filled.GraphicEq
    VizMode.SLIPSTREAM -> Icons.Filled.Waves
    VizMode.ODYSSEY -> Icons.Filled.Sensors
    VizMode.ELECTRIC_IRIS -> Icons.Filled.Sensors
    VizMode.AUDIO_WEB -> Icons.Filled.Waves
    VizMode.CHROMATIC_DOTS -> Icons.Filled.GridOn
    VizMode.STRANGE_ATTRACTOR -> Icons.Filled.RadioButtonChecked
    VizMode.POCKET_LED -> Icons.Filled.GridOn
    VizMode.NEBULA_TUNNEL -> Icons.Filled.GraphicEq
    VizMode.LIQUID_FERROFLUID -> Icons.Filled.Waves
    VizMode.SYNTHWAVE_HORIZON -> Icons.Filled.Sensors
    VizMode.PARTICLE_OCEAN -> Icons.Filled.Waves
    VizMode.HYPERSPACE -> Icons.Filled.Waves
    VizMode.HYPER_K -> Icons.Filled.Waves
}

private fun VizMode.vulkanPreset(): VulkanPreset = when (this) {
    VizMode.NEBULA_TUNNEL -> VulkanPreset.NEBULA_TUNNEL
    VizMode.LIQUID_FERROFLUID -> VulkanPreset.LIQUID_FERROFLUID
    VizMode.SYNTHWAVE_HORIZON -> VulkanPreset.SYNTHWAVE_HORIZON
    VizMode.PARTICLE_OCEAN -> VulkanPreset.PARTICLE_OCEAN
    VizMode.HYPERSPACE -> VulkanPreset.HYPERSPACE
    VizMode.HYPER_K -> VulkanPreset.HYPER_K
    else -> VulkanPreset.NEBULA_TUNNEL
}

private fun fmt(ms: Int): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}
