package com.lumen.viz.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.lumen.viz.audio.AudioEngine
import com.lumen.viz.audio.Frame
import com.lumen.viz.model.AudioSource
import com.lumen.viz.model.Themes
import com.lumen.viz.model.VizMode

@Composable
fun VisualizerScreen(
    engine: AudioEngine,
    status: String?,
    selected: AudioSource,
    onSource: (AudioSource) -> Unit,
) {
    var mode by remember { mutableStateOf(VizMode.BARS) }
    var theme by remember { mutableStateOf(Themes.seafoam) }
    var sens by remember { mutableFloatStateOf(1f) }
    var frame by remember { mutableStateOf(Frame(FloatArray(AudioEngine.BARS), FloatArray(AudioEngine.WAVE))) }
    val sensNow by rememberUpdatedState(sens)

    LaunchedEffect(Unit) {
        while (true) {
            withFrameMillis { frame = engine.frame(System.currentTimeMillis(), sensNow) }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF0b0f10))
            .padding(12.dp)
    ) {
        Text("Lumen", color = Color.White, style = MaterialTheme.typography.titleLarge)
        status?.let { Text(it, color = Color(0xFFaaaaaa), style = MaterialTheme.typography.bodySmall) }

        VisualizerCanvas(
            frame = frame,
            mode = mode,
            theme = theme,
            modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 12.dp)
        )

        ChipRow(AudioSource.entries, { sourceLabel(it) }, selected, onSource)
        ChipRow(VizMode.entries, { it.label }, mode) { mode = it }
        ChipRow(Themes.all, { it.name }, theme) { theme = it }

        Text("Sensitivity", color = Color.White, style = MaterialTheme.typography.bodySmall)
        Slider(value = sens, onValueChange = { sens = it }, valueRange = 0.2f..3f)
    }
}

@Composable
private fun <T> ChipRow(items: List<T>, label: (T) -> String, selected: T, onSelect: (T) -> Unit) {
    Row(
        Modifier
            .horizontalScroll(rememberScrollState())
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items.forEach { item ->
            FilterChip(
                selected = item == selected,
                onClick = { onSelect(item) },
                label = { Text(label(item)) }
            )
        }
    }
}

private fun sourceLabel(s: AudioSource): String = when (s) {
    AudioSource.DEMO -> "Demo"
    AudioSource.MIC -> "Mic"
    AudioSource.FILE -> "File"
    AudioSource.INTERNAL -> "Internal"
}
