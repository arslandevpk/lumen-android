package com.lumen.viz.ui.velo

import com.lumen.viz.model.VizMode

data class PresetAudioResponse(
    val low: Float = 0f,
    val mid: Float = 0f,
    val high: Float = 0f,
    val intensity: Float = 0f,
    val beat: Float = 0f,
    val beatCount: Int = 0,
    val pcmTransient: Float = 0f,
    val pcm: FloatArray? = null,
    val spectrum: FloatArray? = null,
    val stereo: StereoPresetAudio? = null,
)

data class StereoPresetAudio(val left: PresetAudioResponse, val right: PresetAudioResponse)

internal object VeloAudioRouting {
    fun groupBands(bars: FloatArray): FloatArray {
        val bands = FloatArray(3)
        if (bars.isEmpty()) return bands
        for (i in bars.indices) {
            val group = i * bands.size / bars.size
            bands[group] = maxOf(bands[group], bars[i])
        }
        return bands
    }

    fun forPreset(
        mode: VizMode,
        pcm: FloatArray,
        bands: FloatArray,
        spectrum: FloatArray,
        intensity: Float,
        beat: Float,
        beatCount: Int,
        pcmTransient: Float,
    ): PresetAudioResponse {
        val low = bands.getOrElse(0) { 0f }
        val mid = bands.getOrElse(1) { 0f }
        val high = bands.getOrElse(2) { 0f }
        return when (mode) {
            VizMode.STARFIELD -> PresetAudioResponse(
                low = low,
                mid = mid,
                high = high,
                intensity = intensity,
                pcmTransient = pcmTransient,
            )
            VizMode.SLIPSTREAM -> PresetAudioResponse(
                low = low,
                mid = mid,
                high = high,
                beat = beat,
                pcm = pcm,
            )
            VizMode.ODYSSEY -> PresetAudioResponse(
                low = low,
                mid = mid,
                high = high,
                beat = beat,
                beatCount = beatCount,
            )
            VizMode.ELECTRIC_IRIS -> PresetAudioResponse(
                low = (low - 0.1f).coerceAtLeast(0f) * 1.5f,
                mid = (mid - 0.1f).coerceAtLeast(0f) * 1.5f,
                high = (high - 0.15f).coerceAtLeast(0f) * 1.5f,
                beat = beat,
                pcmTransient = pcmTransient,
                spectrum = spectrum,
            )
            VizMode.AUDIO_WEB -> PresetAudioResponse(
                low = low,
                mid = mid,
                high = high,
                intensity = intensity,
                beat = beat.coerceIn(0f, 1f),
                pcmTransient = pcmTransient,
            )
            VizMode.CHROMATIC_DOTS -> PresetAudioResponse(
                low = (low - 0.15f).coerceAtLeast(0f) * 1.15f,
                mid = (mid - 0.15f).coerceAtLeast(0f) * 1.15f,
                high = (high - 0.15f).coerceAtLeast(0f) * 1.15f,
                intensity = intensity,
                beat = maxOf(beat, pcmTransient * 0.65f),
            )
            VizMode.STRANGE_ATTRACTOR -> PresetAudioResponse(
                low = low,
                mid = mid,
                high = high,
                beat = maxOf(beat, pcmTransient * 0.65f),
                pcmTransient = pcmTransient,
            )
            VizMode.POCKET_LED -> PresetAudioResponse(
                pcmTransient = pcmTransient,
                spectrum = spectrum,
            )
            else -> error("$mode does not use the Velo audio renderer")
        }
    }
}
