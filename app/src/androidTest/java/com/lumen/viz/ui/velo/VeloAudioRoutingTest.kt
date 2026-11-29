package com.lumen.viz.ui.velo

import android.os.SystemClock
import android.view.Display
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import com.lumen.viz.DisplayModePolicy
import com.lumen.viz.MainActivity
import com.lumen.viz.audio.AudioFeatureAnalyzer
import com.lumen.viz.audio.AudioResponse
import com.lumen.viz.audio.Fft
import com.lumen.viz.model.VizMode
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VeloAudioRoutingTest {
    @get:Rule
    val activityRule = ActivityScenarioRule(MainActivity::class.java)

    @Test
    fun starfieldRoutingAndDisplay() = verifyPreset(VizMode.STARFIELD)

    @Test
    fun slipstreamRoutingAndDisplay() = verifyPreset(VizMode.SLIPSTREAM)

    @Test
    fun odysseyRoutingAndDisplay() = verifyPreset(VizMode.ODYSSEY)

    @Test
    fun electricIrisRoutingAndDisplay() = verifyPreset(VizMode.ELECTRIC_IRIS)

    @Test
    fun audioWebRoutingAndDisplay() = verifyPreset(VizMode.AUDIO_WEB)

    @Test
    fun chromaticDotsRoutingAndDisplay() = verifyPreset(VizMode.CHROMATIC_DOTS)

    @Test
    fun strangeAttractorRoutingAndDisplay() = verifyPreset(VizMode.STRANGE_ATTRACTOR)

    @Test
    fun pocketLedRoutingAndDisplay() = verifyPreset(VizMode.POCKET_LED)

    private fun verifyPreset(preset: VizMode) {
        val modes = listOf(preset)
        val expectedPcmModes = setOf(VizMode.SLIPSTREAM)
        val expectedSpectrumModes = setOf(VizMode.ELECTRIC_IRIS, VizMode.POCKET_LED)
        val expectedIntensityModes = setOf(VizMode.STARFIELD, VizMode.AUDIO_WEB, VizMode.CHROMATIC_DOTS)
        val expectedTransientModes = setOf(
            VizMode.STARFIELD,
            VizMode.ELECTRIC_IRIS,
            VizMode.AUDIO_WEB,
            VizMode.STRANGE_ATTRACTOR,
            VizMode.POCKET_LED,
        )
        val expectedBeatModes = setOf(
            VizMode.SLIPSTREAM,
            VizMode.ODYSSEY,
            VizMode.ELECTRIC_IRIS,
            VizMode.AUDIO_WEB,
            VizMode.CHROMATIC_DOTS,
            VizMode.STRANGE_ATTRACTOR,
        )
        val frequencies = listOf(100f, 1_000f, 8_000f)
        val fftSizes = intArrayOf(512, 1024, 2048)
        val errors = mutableListOf<String>()
        val results = modes.associateWith { mutableListOf<String>() }

        fun verify(condition: Boolean, message: String) {
            if (!condition) errors += message
        }

        var actualBeat = 0f
        var actualBeatCount = 0
        BeatPulse.reset()
        BeatPulse.update(FloatArray(1024), 0f, 0f)
        val bassOnset = tone(1024, 80f, 0.25f)
        val bassFrame = analyze(bassOnset, 44_100, AudioResponse.gain(AudioResponse.NEUTRAL.toFloat()))
        BeatPulse.update(bassOnset, bassFrame.intensity, 0.016f)
        actualBeat = BeatPulse.envelope
        actualBeatCount = BeatPulse.beatCount
        verify(actualBeat > 0f, "PCM bass onset did not produce the production beat envelope")
        verify(actualBeatCount > 0, "PCM bass onset did not increment the production beat count")

        PcmTransient.reset()
        PcmTransient.update(tone(1024, 200f, 0.02f), 0f)
        val transientInput = FloatArray(1024) { i ->
            val amplitude = if (i < 768) 0.02f else 0.2f
            amplitude * sin(2.0 * PI * 200.0 * i / 44_100.0).toFloat()
        }
        PcmTransient.update(transientInput, 0.016f)
        val pcmAttack = PcmTransient.envelope
        verify(pcmAttack > 0.4f, "PCM transient attack was not detected")
        var priorTransient = pcmAttack
        repeat(12) { frame ->
            PcmTransient.update(tone(1024, 200f, 0.2f), 0.032f + frame * 0.016f)
            verify(PcmTransient.envelope <= priorTransient, "PCM transient release increased unexpectedly")
            verify(
                priorTransient - PcmTransient.envelope < priorTransient * 0.25f,
                "PCM transient release had a discontinuous drop",
            )
            priorTransient = PcmTransient.envelope
        }
        verify(PcmTransient.envelope < pcmAttack * 0.3f, "PCM transient did not release smoothly")
        val releasedTransient = PcmTransient.envelope
        verify(releasedTransient > 0f, "PCM transient release cut off instead of decaying")

        val silence = FloatArray(1024)
        val silentFrame = analyze(silence, 44_100, AudioResponse.gain(AudioResponse.NEUTRAL.toFloat()))
        val silentBands = VeloAudioRouting.groupBands(silentFrame.bars)
        verify(silentBands.all { it == 0f }, "Silence produced non-zero frequency bands")
        verify(silentFrame.intensity == 0f, "Silence produced non-zero intensity")
        verify(silentFrame.spectrum.all { it == 0f }, "Silence produced non-zero spectrum")
        for (mode in modes) {
            val routed = VeloAudioRouting.forPreset(
                mode,
                silence,
                silentBands,
                silentFrame.spectrum,
                silentFrame.intensity,
                0f,
                0,
                0f,
            )
            verify(
                routed.low == 0f && routed.mid == 0f && routed.high == 0f &&
                    routed.intensity == 0f && routed.beat == 0f && routed.pcmTransient == 0f,
                "$mode produced a response to silence",
            )
            results.getValue(mode) += "silence -> ${format(routed)}"
        }
        val transientBands = VeloAudioRouting.groupBands(bassFrame.bars)
        for (mode in modes) {
            val routed = VeloAudioRouting.forPreset(
                mode,
                bassOnset,
                transientBands,
                bassFrame.spectrum,
                bassFrame.intensity,
                0f,
                0,
                releasedTransient,
            )
            val transientFeedsBeat = mode == VizMode.CHROMATIC_DOTS || mode == VizMode.STRANGE_ATTRACTOR
            verify(
                (routed.beat > 0f) == transientFeedsBeat,
                "$mode did not route the PCM transient through its beat control as intended",
            )
            results.getValue(mode) += "transient beat=${routed.beat.fmt()}"
        }

        val groupedResponses = mutableMapOf<Pair<Int, Float>, FloatArray>()
        for (fftSize in fftSizes) {
            for (frequency in frequencies) {
                val pcm = tone(fftSize, frequency, 0.1f)
                val frame = analyze(pcm, 44_100, AudioResponse.gain(AudioResponse.NEUTRAL.toFloat()))
                val bands = VeloAudioRouting.groupBands(frame.bars)
                val expectedGroup = when (frequency) {
                    100f -> 0
                    1_000f -> 1
                    else -> 2
                }
                val measuredGroup = bands.indices.maxBy { bands[it] }
                verify(
                    measuredGroup == expectedGroup,
                    "FFT $fftSize tone $frequency Hz peaked in group $measuredGroup, expected $expectedGroup",
                )
                verify(bands[expectedGroup] > 0.15f, "FFT $fftSize tone $frequency Hz produced no measurable band")
                verify(frame.spectrum.size == 128, "FFT $fftSize did not produce the 128-bin spectrum")
                groupedResponses[fftSize to frequency] = bands

                for (mode in modes) {
                    val routed = VeloAudioRouting.forPreset(
                        mode,
                        pcm,
                        bands,
                        frame.spectrum,
                        frame.intensity,
                        actualBeat,
                        actualBeatCount,
                        releasedTransient,
                    )
                    val usesPcm = mode in expectedPcmModes
                    val usesSpectrum = mode in expectedSpectrumModes
                    verify(
                        (routed.pcm != null) == usesPcm,
                        "$mode direct PCM route ${if (routed.pcm != null) "present" else "missing"}; expected $usesPcm",
                    )
                    verify(
                        (routed.spectrum != null) == usesSpectrum,
                        "$mode spectrum route ${if (routed.spectrum != null) "present" else "missing"}; expected $usesSpectrum",
                    )
                    verify(
                        (routed.intensity > 0f) == (mode in expectedIntensityModes),
                        "$mode intensity route did not match its contract",
                    )
                    verify(
                        (routed.beat > 0f) == (mode in expectedBeatModes),
                        "$mode beat route did not match its contract",
                    )
                    verify(
                        (routed.pcmTransient > 0f) == (mode in expectedTransientModes),
                        "$mode PCM transient route did not match its contract",
                    )
                    if (usesSpectrum) {
                        verify(routed.spectrum === frame.spectrum, "$mode changed its spectrum input")
                        verify(routed.spectrum?.maxOrNull()?.let { it > 0.15f } == true, "$mode did not receive active spectral energy")
                        val peakBin = routed.spectrum?.let { bins ->
                            bins.indices.maxByOrNull { bins[it] }
                        } ?: -1
                        val spectrumPeakMatchesTone = when (frequency) {
                            100f -> peakBin in 0..2
                            1_000f -> peakBin in 2..12
                            else -> peakBin > 20
                        }
                        verify(
                            spectrumPeakMatchesTone,
                            "$mode spectral peak $peakBin did not follow the $frequency Hz tone",
                        )
                    }
                    if (usesPcm) verify(routed.pcm === pcm, "Slipstream did not receive the real PCM window")

                    if (mode != VizMode.POCKET_LED) {
                        val routedBands = floatArrayOf(routed.low, routed.mid, routed.high)
                        verify(
                            routedBands[expectedGroup] > routedBands.indices
                                .filter { it != expectedGroup }
                                .maxOf { routedBands[it] },
                            "$mode lost the $frequency Hz band response",
                        )
                    }
                    results.getValue(mode) += "$fftSize/${frequency.toInt()}Hz -> ${format(routed)}"
                }
            }
        }

        for (frequency in frequencies) {
            val reference = groupedResponses.getValue(1024 to frequency)
            for (fftSize in fftSizes.filter { it != 1024 }) {
                val compared = groupedResponses.getValue(fftSize to frequency)
                val group = when (frequency) {
                    100f -> 0
                    1_000f -> 1
                    else -> 2
                }
                verify(
                    abs(reference[group] - compared[group]) < 0.2f,
                    "FFT size change shifted $frequency Hz response by more than 0.2",
                )
            }
        }

        val sensitivitySteps = intArrayOf(8, AudioResponse.NEUTRAL, 16)
        val sensitivityLevels = sensitivitySteps.map { step ->
            analyze(tone(1024, 1_000f, 0.1f), 44_100, AudioResponse.gain(step.toFloat())).bars
                .let(VeloAudioRouting::groupBands)[1]
        }
        verify(
            sensitivityLevels[0] < sensitivityLevels[1] && sensitivityLevels[1] < sensitivityLevels[2],
            "Sensitivity changes were not monotonic: $sensitivityLevels",
        )

        val sweepAnalyzer = AudioFeatureAnalyzer()
        var priorSweepGroup = 0
        for (frequency in listOf(100f, 250f, 500f, 1_000f, 2_000f, 4_000f, 8_000f)) {
            val pcm = tone(2048, frequency, 0.1f)
            val magnitudes = Fft.magnitudes(pcm)
            var bars = FloatArray(48)
            var spectrum = FloatArray(128)
            repeat(15) {
                bars = sweepAnalyzer.bands(magnitudes, 44_100f / 2048f, 1f, 1000f / 60f)
                spectrum = sweepAnalyzer.spectrum(magnitudes, 1f, 1000f / 60f)
            }
            val grouped = VeloAudioRouting.groupBands(bars)
            val group = grouped.indices.maxBy { grouped[it] }
            verify(group >= priorSweepGroup, "Frequency sweep reversed from group $priorSweepGroup to $group at $frequency Hz")
            priorSweepGroup = group
            for (mode in modes) {
                val routed = VeloAudioRouting.forPreset(
                    mode,
                    pcm,
                    grouped,
                    spectrum,
                    bars.maxOrNull() ?: 0f,
                    actualBeat,
                    actualBeatCount,
                    releasedTransient,
                )
                if (mode != VizMode.POCKET_LED) {
                    verify(
                        maxOf(routed.low, routed.mid, routed.high) > 0f,
                        "$mode lost sweep energy at $frequency Hz",
                    )
                } else {
                    verify(routed.spectrum?.maxOrNull()?.let { it > 0f } == true, "Pocket LED lost sweep spectrum at $frequency Hz")
                }
                results.getValue(mode) += "sweep ${frequency.toInt()}Hz group=$group"
            }
        }

        val routedSensitivity = modes.associateWith { mutableListOf<Float>() }
        val sensitivityAnalyzer = AudioFeatureAnalyzer()
        val sensitivityTone = Fft.magnitudes(tone(1024, 1_000f, 0.1f))
        var priorLevel = 0f
        repeat(12) {
            priorLevel = VeloAudioRouting.groupBands(
                sensitivityAnalyzer.bands(sensitivityTone, 44_100f / 1024f, 1f, 1000f / 60f),
            )[1]
        }
        for (step in AudioResponse.NEUTRAL + 1..AudioResponse.NEUTRAL + 4) {
            val current = VeloAudioRouting.groupBands(
                sensitivityAnalyzer.bands(
                    sensitivityTone,
                    44_100f / 1024f,
                    AudioResponse.gain(step.toFloat()),
                    1000f / 60f,
                ),
            )[1]
            verify(current >= priorLevel, "Sensitivity step $step reduced the mid-band response")
            verify(current - priorLevel < 0.03f, "Sensitivity step $step caused a discontinuous response jump")
            priorLevel = current
        }
        for (step in sensitivitySteps) {
            val frame = analyze(
                tone(1024, 1_000f, 0.1f),
                44_100,
                AudioResponse.gain(step.toFloat()),
            )
            val grouped = VeloAudioRouting.groupBands(frame.bars)
            for (mode in modes) {
                val routed = VeloAudioRouting.forPreset(
                    mode,
                    tone(1024, 1_000f, 0.1f),
                    grouped,
                    frame.spectrum,
                    frame.intensity,
                    actualBeat,
                    actualBeatCount,
                    releasedTransient,
                )
                routedSensitivity.getValue(mode) += if (mode == VizMode.POCKET_LED) {
                    routed.spectrum?.maxOrNull() ?: 0f
                } else {
                    maxOf(routed.low, routed.mid, routed.high)
                }
            }
        }
        for (mode in modes) {
            val levels = routedSensitivity.getValue(mode)
            verify(levels[0] <= levels[1] && levels[1] <= levels[2], "$mode sensitivity response was not monotonic: $levels")
            verify(levels[2] > 0f, "$mode did not respond at the highest sensitivity")
            results.getValue(mode) += "sensitivity[8,12,16]=${levels.joinToString { it.fmt() }}"
        }

        PcmTransient.reset()
        repeat(8) { PcmTransient.update(FloatArray(512), it * 0.016f) }
        verify(PcmTransient.envelope == 0f, "Silence generated a PCM transient")

        logVeloCheck(preset, "Direct PCM assertions",
            "Feed generated PCM directly into the production analyzer and preset routing.",
            errors.isEmpty(), errors.joinToString("\n").take(2500).ifEmpty { "All direct PCM assertions passed." })
        results.getValue(preset).forEachIndexed { index, measurement ->
            logVeloCheck(preset, "Direct PCM measurement $index", "Measured analyzer or routing output.",
                true, measurement)
        }

        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val configurator = Configurator.getInstance()
        val originalIdleTimeout = configurator.waitForIdleTimeout
        // Lumen renders continuously, so use bounded view polling instead of global UI idleness.
        configurator.waitForIdleTimeout = 0L
        try {
            verifyRealtimeDisplay(device, modes, results, errors)
            if (selectPreset(device, preset)) {
                verifyLivePlayback(activityRule.scenario, device, preset, errors)
            } else {
                errors += "$preset: real-playback preset selection failed"
            }
        } finally {
            configurator.waitForIdleTimeout = originalIdleTimeout
        }

        println("Per-preset audio route results:")
        modes.forEach { mode -> println("$mode: ${results.getValue(mode).joinToString("; ")}") }
        assertTrue(errors.joinToString(separator = "\n", prefix = "Audio routing failures:\n"), errors.isEmpty())
    }

    private fun verifyRealtimeDisplay(
        device: UiDevice,
        modes: List<VizMode>,
        results: Map<VizMode, MutableList<String>>,
        errors: MutableList<String>,
    ) {
        for (mode in modes) {
            var expectedMode: Display.Mode? = null
            activityRule.scenario.onActivity { activity ->
                val display = activity.display
                if (display != null) {
                    expectedMode = DisplayModePolicy.select(
                        display.supportedModes,
                        display.mode,
                        requestedRate = 120f,
                        useVeloRefreshPolicy = true,
                    )
                }
            }
            val expected = expectedMode
            if (expected == null) {
                errors += "$mode: no supported 120/90/60 Hz display mode was selected"
                continue
            }

            if (!selectPreset(device, mode)) {
                errors += "$mode: could not select the preset in the mode row"
                continue
            }

            val displayDeadline = SystemClock.elapsedRealtime() + DISPLAY_SWITCH_TIMEOUT_MS
            var displayState = readDisplayState()
            while (
                SystemClock.elapsedRealtime() < displayDeadline &&
                (displayState.first != expected.modeId || displayState.second?.modeId != expected.modeId)
            ) {
                Thread.sleep(POLL_INTERVAL_MS)
                displayState = readDisplayState()
            }
            if (displayState.first != expected.modeId || displayState.second?.modeId != expected.modeId) {
                errors += "$mode: display did not switch to selected mode ${expected.modeId}"
            }
            VeloRenderMetrics.resetFrames(mode)

            val deadline = SystemClock.elapsedRealtime() + METRICS_TIMEOUT_MS
            var snapshot = VeloRenderMetrics.snapshot(mode)
            while (
                SystemClock.elapsedRealtime() < deadline &&
                (snapshot == null || snapshot.frameCount < 2 ||
                    snapshot.lastFrameNanos - snapshot.firstFrameNanos < MIN_MEASURED_NANOS)
            ) {
                Thread.sleep(POLL_INTERVAL_MS)
                snapshot = VeloRenderMetrics.snapshot(mode)
            }

            if (snapshot == null || snapshot.frameCount < 2 ||
                snapshot.lastFrameNanos - snapshot.firstFrameNanos < MIN_MEASURED_NANOS
            ) {
                errors += "$mode: renderer did not produce enough real-time frame samples"
                continue
            }

            val (preferredModeId, actual) = readDisplayState()
            val measuredSeconds = (snapshot.lastFrameNanos - snapshot.firstFrameNanos) / NANOS_PER_SECOND
            val measuredFps = (snapshot.frameCount - 1) / measuredSeconds
            val displayResolutionMatches = actual != null &&
                actual.physicalWidth == expected.physicalWidth &&
                actual.physicalHeight == expected.physicalHeight
            val actualRefreshMatches = actual != null &&
                abs(actual.refreshRate - expected.refreshRate) < 0.5f
            val preferredModeMatches = preferredModeId == expected.modeId
            val fpsMeetsDisplayRate = actual != null &&
                measuredFps >= expected.refreshRate.toDouble() * MIN_RENDER_RATE_RATIO &&
                measuredFps <= expected.refreshRate.toDouble() * MAX_RENDER_RATE_RATIO

            logVeloCheck(mode, "Resolution", "Compare the active display with the selected mode and check the actual GL surface.",
                displayResolutionMatches && snapshot.width > 0 && snapshot.height > 0,
                "display=${actual?.physicalWidth}x${actual?.physicalHeight}; expected=${expected.physicalWidth}x${expected.physicalHeight}; surface=${snapshot.width}x${snapshot.height}")
            logVeloCheck(mode, "Refresh rate", "Verify the requested mode and the active emulator refresh rate.",
                preferredModeMatches && actualRefreshMatches && actual?.modeId == expected.modeId,
                "active=${actual?.refreshRate} Hz; expected=${expected.refreshRate} Hz")
            logVeloCheck(mode, "Rendered FPS", "Measure real renderer timestamps and compare with the existing FPS bounds.",
                fpsMeetsDisplayRate, "rendered=${measuredFps.toFloat().fmt()} FPS over $measuredSeconds seconds")

            if (!preferredModeMatches) {
                errors += "$mode: preferred display mode $preferredModeId, expected ${expected.modeId}"
            }
            if (!actualRefreshMatches) {
                errors += "$mode: active refresh rate ${actual?.refreshRate} Hz, expected ${expected.refreshRate} Hz"
            }
            if (!displayResolutionMatches) {
                errors += "$mode: active display resolution did not match ${expected.physicalWidth}x${expected.physicalHeight}"
            }
            if (snapshot.width <= 0 || snapshot.height <= 0) {
                errors += "$mode: renderer reported an invalid surface size ${snapshot.width}x${snapshot.height}"
            }
            if (!fpsMeetsDisplayRate) {
                errors += "$mode: measured ${measuredFps.toFloat().fmt()} FPS against active ${actual?.refreshRate} Hz"
            }
            results.getValue(mode) +=
                "target=${expected.physicalWidth}x${expected.physicalHeight}@${expected.refreshRate}Hz " +
                    "display=${actual?.physicalWidth}x${actual?.physicalHeight}@${actual?.refreshRate}Hz " +
                    "surface=${snapshot.width}x${snapshot.height} " +
                    "render=${measuredFps.toFloat().fmt()}FPS (${snapshot.frameCount} frames)"
        }
    }

    private fun selectPreset(device: UiDevice, mode: VizMode): Boolean {
        val deadline = SystemClock.elapsedRealtime() + SELECTOR_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                val chip = device.findObject(By.text(mode.label))
                if (chip != null) {
                    val center = chip.visibleCenter
                    if (device.click(center.x, center.y)) return true
                } else {
                    val anchor = VizMode.entries.firstNotNullOfOrNull { visibleMode ->
                        device.findObject(By.text(visibleMode.label))?.let { visibleMode to it.visibleCenter }
                    }
                    if (anchor == null) {
                        device.click(device.displayWidth / 2, device.displayHeight / 2)
                    } else {
                        val left = device.displayWidth / 10
                        val right = device.displayWidth * 9 / 10
                        val y = anchor.second.y
                        if (anchor.first.ordinal < mode.ordinal) device.swipe(right, y, left, y, 20)
                        else device.swipe(left, y, right, y, 20)
                    }
                }
            } catch (_: androidx.test.uiautomator.StaleObjectException) {
                // The chip can be recreated while its accessibility bounds are being read.
            }
            Thread.sleep(SELECTOR_SETTLE_MS)
        }
        return false
    }

    private fun readDisplayState(): Pair<Int, Display.Mode?> {
        var preferredModeId = 0
        var actualMode: Display.Mode? = null
        activityRule.scenario.onActivity { activity ->
            preferredModeId = activity.window.attributes.preferredDisplayModeId
            actualMode = activity.display?.mode
        }
        return preferredModeId to actualMode
    }

    private data class AnalyzedAudio(
        val bars: FloatArray,
        val spectrum: FloatArray,
        val intensity: Float,
    )

    private fun analyze(pcm: FloatArray, sampleRate: Int, sensitivity: Float): AnalyzedAudio {
        val magnitudes = Fft.magnitudes(pcm)
        val analyzer = AudioFeatureAnalyzer()
        var bars = FloatArray(48)
        var spectrum = FloatArray(128)
        repeat(16) {
            bars = analyzer.bands(magnitudes, sampleRate.toFloat() / pcm.size, sensitivity, 1000f / 60f)
            spectrum = analyzer.spectrum(magnitudes, sensitivity, 1000f / 60f)
        }
        return AnalyzedAudio(bars, spectrum, bars.maxOrNull() ?: 0f)
    }

    private fun tone(size: Int, frequency: Float, amplitude: Float): FloatArray =
        FloatArray(size) { i ->
            amplitude * sin(2.0 * PI * frequency * i / 44_100.0).toFloat()
        }

    private fun format(response: PresetAudioResponse): String =
        "bands=${response.low.fmt()},${response.mid.fmt()},${response.high.fmt()} " +
            "beat=${response.beat.fmt()} transient=${response.pcmTransient.fmt()} " +
            "pcm=${response.pcm?.size ?: 0} samples " +
            "spectrum=${response.spectrum?.let { bins -> bins.indices.maxByOrNull { bins[it] } } ?: "none"}"

    private fun Float.fmt(): String = "%.2f".format(this)

    private companion object {
        const val SELECTOR_TIMEOUT_MS = 30_000L
        const val SELECTOR_SETTLE_MS = 400L
        const val METRICS_TIMEOUT_MS = 15_000L
        const val DISPLAY_SWITCH_TIMEOUT_MS = 5_000L
        const val POLL_INTERVAL_MS = 100L
        const val MIN_MEASURED_NANOS = 1_800_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000.0
        const val MIN_RENDER_RATE_RATIO = 0.60
        const val MAX_RENDER_RATE_RATIO = 1.20
    }
}
