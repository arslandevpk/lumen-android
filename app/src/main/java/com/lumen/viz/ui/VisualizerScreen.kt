package com.lumen.viz.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumen.viz.audio.AudioEngine
import com.lumen.viz.audio.Frame
import com.lumen.viz.model.AudioSource
import com.lumen.viz.model.Themes
import com.lumen.viz.model.VizMode
import kotlinx.coroutines.delay

// Colours copied from the web styles.css tokens.
private val BG = Color(0xFF07080A)
private val SURFACE = Color(0xFF13151A)
private val FG = Color(0xFFEEF1F4)
private val MUTED = Color(0xFF8B919C)
private val SUBTLE = Color(0xFF6B717C)
private val ACCENT = Color(0xFF8EC4B8)
private val ACCENT_FG = Color(0xFF07110F)
private val DANGER = Color(0xFFD97868)
private val BORDER = Color(0x1AEEF1F4)

// Web uses Fraunces (display) and Outfit (body). Serif/Default are stand-ins until
// those TTFs are added under app/src/main/res/font (see notes).
private val DISPLAY = FontFamily.Serif
private val BODY = FontFamily.SansSerif

@Composable
fun VisualizerScreen(
    engine: AudioEngine,
    error: String?,
    selected: AudioSource,
    fileName: String?,
    fullscreen: Boolean,
    onSource: (AudioSource) -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Float) -> Unit,
    onFullscreen: () -> Unit,
) {
    var mode by remember { mutableStateOf(VizMode.BARS) }
    var theme by remember { mutableStateOf(Themes.seafoam) }
    var sens by remember { mutableFloatStateOf(1f) }
    var intro by remember { mutableStateOf(true) }
    var activity by remember { mutableIntStateOf(0) }
    var chrome by remember { mutableStateOf(true) }
    var playing by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var time by remember { mutableStateOf(0 to 0) }
    var frame by remember {
        mutableStateOf(Frame(FloatArray(AudioEngine.BARS), FloatArray(AudioEngine.WAVE)))
    }
    val sensNow by rememberUpdatedState(sens)

    // Chrome hides after 3.2 s without touch (web behaviour).
    LaunchedEffect(activity) {
        chrome = true
        delay(3200)
        chrome = false
    }
    // Intro dismisses after 5.2 s.
    LaunchedEffect(Unit) {
        delay(5200)
        intro = false
    }
    // Per-frame render state.
    LaunchedEffect(Unit) {
        while (true) {
            withFrameMillis {
                frame = engine.frame(System.currentTimeMillis(), sensNow)
                playing = engine.isPlaying()
                val (p, d) = engine.position()
                time = p to d
                progress = if (d > 0) p.toFloat() / d else 0f
            }
        }
    }

    val showChrome = chrome || error != null

    Box(
        Modifier
            .fillMaxSize()
            .background(BG)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent()
                        activity++
                        intro = false
                    }
                }
            }
    ) {
        VisualizerCanvas(frame, mode, theme, Modifier.fillMaxSize())

        // Header
        AnimatedVisibility(
            visible = showChrome || intro,
            modifier = Modifier.align(Alignment.TopStart),
            enter = fadeIn(), exit = fadeOut(),
        ) {
            Column(Modifier.statusBarsPadding().padding(horizontal = 20.dp, vertical = 20.dp)) {
                Text(
                    "Lumen",
                    color = FG, fontFamily = DISPLAY, fontWeight = FontWeight.Medium,
                    fontSize = 20.sp, letterSpacing = (-0.6).sp,
                )
                Text(
                    when (selected) {
                        AudioSource.MIC -> "Microphone"
                        AudioSource.FILE -> "Track"
                        AudioSource.INTERNAL -> "Internal audio"
                        AudioSource.DEMO -> "Idle"
                    },
                    color = MUTED, fontFamily = BODY, fontSize = 12.sp,
                )
            }
        }

        // Intro overlay
        AnimatedVisibility(
            visible = intro,
            modifier = Modifier.fillMaxSize(),
            enter = fadeIn(), exit = fadeOut(),
        ) {
            Column(
                Modifier.fillMaxSize().padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "Lumen",
                    color = FG, fontFamily = DISPLAY, fontWeight = FontWeight.Medium,
                    fontSize = 52.sp, letterSpacing = (-1.5).sp,
                )
                Spacer(Modifier.height(12.dp))
                Text("Sound, made visible.", color = MUTED, fontFamily = BODY, fontSize = 16.sp)
                Spacer(Modifier.height(32.dp))
                Text("Use a microphone or pick a track.", color = SUBTLE, fontFamily = BODY, fontSize = 14.sp)
            }
        }

        // Control dock
        AnimatedVisibility(
            visible = showChrome,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(), exit = fadeOut(),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, BG.copy(alpha = 0.9f))))
                    .navigationBarsPadding()
                    .padding(top = 48.dp, start = 12.dp, end = 12.dp, bottom = 12.dp)
                    .clip2(RoundedCornerShape(28.dp))
                    .background(SURFACE.copy(alpha = 0.92f))
                    .border(1.dp, BORDER, RoundedCornerShape(28.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                error?.let {
                    Text(it, color = DANGER, fontFamily = BODY, fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }

                if (selected == AudioSource.FILE && fileName != null) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            fileName, color = MUTED, fontFamily = BODY, fontSize = 12.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "${fmt(time.first)} / ${fmt(time.second)}",
                            color = SUBTLE, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                        )
                    }
                    Slider(
                        value = progress,
                        onValueChange = onSeek,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        colors = SliderDefaults.colors(
                            thumbColor = Color.Transparent,
                            activeTrackColor = ACCENT,
                            inactiveTrackColor = FG.copy(alpha = 0.1f),
                        ),
                    )
                }

                // Row 1: sources + transport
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
                }

                // Row 2: modes
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    VizMode.entries.forEach { m ->
                        ModeChip(
                            label = m.label,
                            icon = modeIcon(m),
                            active = mode == m,
                            onClick = { mode = m },
                        )
                    }
                }

                // Row 3: themes, sensitivity, fullscreen
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Themes.all.forEach { t ->
                            Box(
                                Modifier
                                    .size(28.dp)
                                    .clip2(CircleShape)
                                    .background(t.stops[1])
                                    .border(
                                        if (theme == t) 2.dp else 1.dp,
                                        if (theme == t) FG else Color(0x24EEF1F4),
                                        CircleShape,
                                    )
                                    .clickable(role = Role.Button, onClickLabel = t.name) { theme = t }
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Slider(
                            value = sens,
                            onValueChange = { sens = (Math.round(it / 0.05f) * 0.05f).coerceIn(0.4f, 2.4f) },
                            valueRange = 0.4f..2.4f,
                            steps = 39,
                            modifier = Modifier.widthIn(min = 112.dp, max = 160.dp),
                            colors = SliderDefaults.colors(
                                thumbColor = FG,
                                activeTrackColor = ACCENT,
                                inactiveTrackColor = FG.copy(alpha = 0.1f),
                            ),
                        )
                        IconButton(
                            if (fullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                            if (fullscreen) "Exit fullscreen" else "Enter fullscreen",
                        ) { onFullscreen() }
                    }
                }
            }
        }
    }
}

@Composable
private fun IconButton(
    icon: ImageVector,
    label: String,
    active: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(44.dp)
            .clip2(RoundedCornerShape(12.dp))
            .background(if (active) ACCENT else Color.Transparent)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = when {
                !enabled -> FG.copy(alpha = 0.3f)
                active -> ACCENT_FG
                else -> FG.copy(alpha = 0.8f)
            },
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun ModeChip(label: String, icon: ImageVector, active: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .height(36.dp)
            .clip2(RoundedCornerShape(8.dp))
            .background(if (active) SURFACE else Color.Transparent)
            .border(1.dp, if (active) BORDER else Color.Transparent, RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, contentDescription = null, tint = if (active) FG else FG.copy(alpha = 0.8f),
            modifier = Modifier.size(16.dp))
        Text(label, color = if (active) FG else FG.copy(alpha = 0.8f),
            fontFamily = BODY, fontWeight = FontWeight.Medium, fontSize = 14.sp)
    }
}

private fun modeIcon(m: VizMode): ImageVector = when (m) {
    VizMode.BARS -> Icons.Filled.GraphicEq
    VizMode.ORBIT -> Icons.Filled.RadioButtonChecked
    VizMode.PULSE -> Icons.Filled.Sensors
    VizMode.WAVE -> Icons.Filled.Waves
    VizMode.MIRROR -> Icons.Filled.Equalizer
    VizMode.DOTS -> Icons.Filled.GridOn
}

private fun fmt(ms: Int): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}

// Clip helper: Modifier.clip with a shape, named to avoid clashing with the overload import.
private fun Modifier.clip2(shape: androidx.compose.ui.graphics.Shape): Modifier =
    this.clip(shape)
