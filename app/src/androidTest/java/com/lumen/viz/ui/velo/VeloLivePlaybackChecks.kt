package com.lumen.viz.ui.velo

import android.Manifest
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.lumen.viz.MainActivity
import com.lumen.viz.model.VizMode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.json.JSONObject

private const val TAG = "VeloLiveChecks"
private const val RATE = 44_100
private const val BURST_MS = 3_000
private const val RELEASE_MS = 4_000

internal fun verifyLivePlayback(
    scenario: ActivityScenario<MainActivity>,
    device: UiDevice,
    mode: VizMode,
    errors: MutableList<String>,
) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val microphone = Manifest.permission.RECORD_AUDIO
    val granted = android.content.pm.PackageManager.PERMISSION_GRANTED
    if (context.checkSelfPermission(microphone) != granted) {
        try {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, microphone)
        } catch (error: SecurityException) {
            throw AssertionError("Allow microphone access for Lumen in Android Settings before running the phone tests.", error)
        }
        check(context.checkSelfPermission(microphone) == granted) { "Lumen microphone permission was not granted." }
    }
    val steady = File(context.cacheDir, "velo-steady.wav")
    val burst = File(context.cacheDir, "velo-burst.wav")
    writeFixture(steady, 45, false)
    writeFixture(burst, 9, true)

    fun checkComponent(name: String, description: String, block: () -> String) {
        val result = runCatching(block)
        val detail = result.getOrElse { it.message ?: it.javaClass.simpleName }
        logVeloCheck(mode, name, description, result.isSuccess, detail)
        if (result.isFailure) errors += "${mode.label} $name: $detail"
    }

    fun play(file: File) {
        scenario.onActivity { it.openAudioFile(Uri.fromFile(file)) }
    }

    try {
        play(steady)
        checkComponent("Real playback", "Require a MediaPlayer capture frame to reach the selected renderer.") {
            val observed = awaitRender(mode) { it.level() > 0.04f }
            "position=${observed.capture.positionMs} ms; routed level=${observed.level()}"
        }

        for ((index, size) in listOf(512, 1024, 2048).withIndex()) {
            checkComponent("FFT $size", "Set the FFT control and verify the actual captured window and live routed energy.") {
                selectFft(device, index)
                val observed = awaitRender(mode) { it.capture.requestedFftSize == size && it.level() > 0.04f }
                check(observed.effectiveFftSize == size) {
                    "Requested $size, playback capture supplied ${observed.effectiveFftSize}."
                }
                "requested=$size; effective=${observed.effectiveFftSize}; routed level=${observed.level()}"
            }
        }

        val fftProfiles = mutableMapOf<Int, MutableList<DoubleArray>>()
        for ((index, size) in listOf(512, 1024, 2048).withIndex()) {
            checkComponent("FFT $size image samples", "Replay the same recording and capture two matched image profiles.") {
                selectFft(device, index)
                val profiles = fftProfiles.getOrPut(size) { mutableListOf() }
                repeat(2) {
                    val started = System.nanoTime()
                    play(steady)
                    profiles += captureFftProfile(mode, size, started)
                }
                "Collected two sets of eight rendered screen samples."
            }
        }
        checkComponent("FFT visual response", "Compare each FFT pair against same-size replay variation.") {
            val pairs = listOf(512 to 1024, 512 to 2048, 1024 to 2048)
            check(fftProfiles.values.count { it.size == 2 } == 3) { "One or more FFT settings could not be captured." }
            val differences = pairs.map { (a, b) ->
                val (a1, a2) = fftProfiles.getValue(a)
                val (b1, b2) = fftProfiles.getValue(b)
                val noise = maxOf(distance(a1, a2), distance(b1, b2))
                val separation = minOf(distance(a1, b1), distance(a1, b2), distance(a2, b1), distance(a2, b2))
                Triple("$a/$b", separation, noise)
            }
            val details = differences.joinToString("; ") { (pair, separation, noise) ->
                "$pair: image difference=$separation, replay variation=$noise"
            }
            check(differences.all { (_, separation, noise) -> separation > noise + 0.10 }) { details }
            details
        }

        checkComponent("Sensitivity", "Move the real slider and compare routed levels during the same steady recording.") {
            tapSlider(device, "Sensitivity", 0.10)
            val low = awaitRender(mode) { it.capture.sensitivity < 1f && it.level() > 0f }
            SystemClock.sleep(500)
            val settledLow = awaitRender(mode) { it.capture.sensitivity == low.capture.sensitivity }
            tapSlider(device, "Sensitivity", 0.90)
            val high = awaitRender(mode) { it.capture.sensitivity > 1f }
            SystemClock.sleep(500)
            val settledHigh = awaitRender(mode) { it.capture.sensitivity == high.capture.sensitivity }
            check(settledHigh.level() > settledLow.level() + 0.005f) {
                "Low=${settledLow.level()}, high=${settledHigh.level()}."
            }
            "gain=${low.capture.sensitivity}→${high.capture.sensitivity}; level=${settledLow.level()}→${settledHigh.level()}"
        }

        checkComponent("Sensitivity visual response", "Compare low and high slider settings against same-setting replay variation at a fixed FFT.") {
            selectFft(device, 1)
            fun profiles(fraction: Double, gainMatches: (Float) -> Boolean): List<DoubleArray> {
                tapSlider(device, "Sensitivity", fraction)
                return List(2) {
                    val started = System.nanoTime()
                    play(steady)
                    captureFftProfile(mode, 1024, started, gainMatches)
                }
            }

            val (low1, low2) = profiles(0.10) { it < 1f }
            val (high1, high2) = profiles(0.90) { it > 1f }
            val noise = maxOf(distance(low1, low2), distance(high1, high2))
            val separation = minOf(distance(low1, high1), distance(low1, high2),
                distance(low2, high1), distance(low2, high2))
            val detail = "Low/high image difference=$separation; same-setting replay variation=$noise."
            check(separation > noise + 0.10) { detail }
            detail
        }

        val burstStarted = System.nanoTime()
        play(burst)
        val samples = mutableListOf<PixelSample>()
        val deadline = SystemClock.elapsedRealtime() + 11_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val current = VeloRenderMetrics.playbackSnapshot(mode)
            if (current != null && current.capture.capturedAtNanos >= burstStarted &&
                current.capture.positionMs >= 800 &&
                current.capture.capturedAtNanos != samples.lastOrNull()?.render?.capture?.capturedAtNanos
            ) {
                val image = instrumentation.uiAutomation.takeScreenshot()
                if (image != null) {
                    try {
                        var brightness = 0L
                        var count = 0
                        for (y in image.height / 6 until image.height * 2 / 3 step 12) {
                            for (x in image.width / 8 until image.width * 7 / 8 step 12) {
                                val pixel = image.getPixel(x, y)
                                brightness += maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
                                count++
                            }
                        }
                        samples += PixelSample(current, brightness.toDouble() / count)
                    } finally {
                        image.recycle()
                    }
                }
                if (current.capture.positionMs > 5_800) break
            }
            SystemClock.sleep(40)
        }
        val quiet = samples.filter { it.position in 1_000..2_800 }
        val active = samples.filter { it.position in 3_050..3_950 }
        val tail = samples.filter { it.position in 4_500..5_800 }

        checkComponent("Silence", "Measure the routed signal during the silent segment of real playback.") {
            check(quiet.isNotEmpty()) { "No real playback frames in the silence interval." }
            val peak = quiet.maxOf { it.render.level() }
            check(peak < 0.10f) { "Silent interval peak=$peak." }
            "peak=$peak from ${quiet.size} samples"
        }
        checkComponent("Beat and transient routing", "Compare beat and transient controls that the preset actually consumes across the real onset.") {
            check(quiet.isNotEmpty() && active.isNotEmpty()) { "Missing silence or burst samples." }
            val usesBeat = mode.usesVeloBeatPulse
            val usesTransient = mode in setOf(VizMode.STARFIELD, VizMode.ELECTRIC_IRIS, VizMode.AUDIO_WEB,
                VizMode.STRANGE_ATTRACTOR, VizMode.POCKET_LED)
            if (usesBeat) check(active.maxOf { it.render.audio.beat } > quiet.maxOf { it.render.audio.beat }) {
                "Expected routed beat did not increase."
            }
            if (usesTransient) {
                val peak = active.maxOf { it.render.audio.pcmTransient }
                check(peak > quiet.maxOf { it.render.audio.pcmTransient }) { "Expected routed transient did not attack." }
                check(tail.isNotEmpty() && tail.last().render.audio.pcmTransient < peak) { "Transient did not decay." }
            }
            "beat peak=${active.maxOf { it.render.audio.beat }} (route=$usesBeat); " +
                "transient peak=${active.maxOf { it.render.audio.pcmTransient }} (route=$usesTransient)"
        }
        checkComponent("Audio attack and release", "Measure the rise after the real onset and the decay after the recording returns to silence.") {
            check(quiet.isNotEmpty() && active.isNotEmpty() && tail.isNotEmpty()) { "Missing playback windows." }
            val peak = active.maxOf { it.render.level() }
            val baseline = quiet.maxOf { it.render.level() }
            val released = tail.last().render.level()
            check(peak > baseline + 0.05f && released < peak * 0.5f) {
                "Baseline=$baseline, peak=$peak, release=$released."
            }
            "baseline=$baseline; peak=$peak; release=$released"
        }
        checkComponent("Audio-to-render sync", "Measure capture-to-draw delay and require a visible response after the known playback onset.") {
            check(quiet.size >= 3 && active.isNotEmpty()) { "Insufficient captured screenshots." }
            val baseline = quiet.map { it.brightness }.average()
            val noise = quiet.maxOf { abs(it.brightness - baseline) }
            val onset = active.firstOrNull { abs(it.brightness - baseline) > noise + 0.1 }
                ?: error("Burst pixels did not exceed the measured silent variation ($noise).")
            val onsetMs = onset.position - BURST_MS
            val drawMs = (onset.render.renderedAtNanos - onset.render.capture.capturedAtNanos) / 1_000_000
            check(onsetMs <= 500 && drawMs in 0..150) { "Visual onset=${onsetMs} ms; capture-to-draw=${drawMs} ms." }
            "visible onset=${onsetMs} ms; capture-to-draw=${drawMs} ms"
        }
        checkComponent("Native-size fullscreen surface", "Enter fullscreen and require a 1264 × 2780 GL surface and screenshot.") {
            val button = awaitUi(device, "Enter fullscreen")
            val center = button.visibleCenter
            check(device.click(center.x, center.y))
            val until = SystemClock.elapsedRealtime() + 6_000
            var surface = VeloRenderMetrics.snapshot(mode)
            while (SystemClock.elapsedRealtime() < until &&
                (surface?.width != 1264 || surface.height != 2780)) {
                SystemClock.sleep(100)
                surface = VeloRenderMetrics.snapshot(mode)
            }
            val image = instrumentation.uiAutomation.takeScreenshot() ?: error("Fullscreen screenshot unavailable.")
            try {
                val detail = "GL surface=${surface?.width}×${surface?.height}; screenshot=${image.width}×${image.height}"
                check(surface?.width == 1264 && surface.height == 2780 &&
                    image.width == 1264 && image.height == 2780) { detail }
                detail
            } finally {
                image.recycle()
            }
        }
    } finally {
        steady.delete()
        burst.delete()
    }
}

internal fun logVeloCheck(mode: VizMode, name: String, purpose: String, passed: Boolean, detail: String) {
    Log.i(TAG, JSONObject()
        .put("preset", mode.label).put("check", name).put("purpose", purpose)
        .put("result", if (passed) "Passed" else "Failed")
        .put("detail", detail).toString())
}

private data class PixelSample(val render: VeloPlaybackRender, val brightness: Double) {
    val position: Int get() = render.capture.positionMs
}

private fun VeloPlaybackRender.level(): Float =
    maxOf(audio.low, audio.mid, audio.high, audio.intensity, audio.spectrum?.maxOrNull() ?: 0f)

private fun awaitRender(mode: VizMode, match: (VeloPlaybackRender) -> Boolean): VeloPlaybackRender {
    val deadline = SystemClock.elapsedRealtime() + 4_000L
    while (SystemClock.elapsedRealtime() < deadline) {
        val sample = VeloRenderMetrics.playbackSnapshot(mode)
        if (sample != null && System.nanoTime() - sample.renderedAtNanos < 500_000_000L && match(sample)) return sample
        SystemClock.sleep(40)
    }
    error("No fresh matching MediaPlayer capture reached ${mode.label}.")
}

private fun awaitUi(device: UiDevice, name: String, byText: Boolean = false): androidx.test.uiautomator.UiObject2 {
    val selector = if (byText) By.text(name) else By.desc(name)
    return device.wait(androidx.test.uiautomator.Until.findObject(selector), 3_000L)
        ?: error("Control unavailable: $name")
}

private fun selectFft(device: UiDevice, index: Int) {
    val center = awaitUi(device, "FFT size").visibleCenter
    check(device.click(center.x, center.y))
    try {
        tapSlider(device, "FFT window", listOf(0.08, 0.5, 0.92)[index])
    } finally {
        awaitUi(device, "Done", byText = true).click()
    }
}

private fun captureFftProfile(
    mode: VizMode,
    size: Int,
    started: Long,
    gainMatches: (Float) -> Boolean = { true },
): DoubleArray {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val profile = DoubleArray(24)
    for (position in 700..1400 step 100) {
        val render = awaitRender(mode) {
            it.capture.capturedAtNanos >= started && it.capture.requestedFftSize == size &&
                it.effectiveFftSize == size && gainMatches(it.capture.sensitivity) && it.capture.positionMs >= position
        }
        check(render.capture.positionMs < position + 250) { "Missed the $size capture window at $position ms." }
        val image = automation.takeScreenshot() ?: error("Could not capture FFT $size output.")
        try {
            for (row in 0..3) for (column in 0..5) {
                var sum = 0
                var count = 0
                for (dy in 0..4) for (dx in 0..4) {
                    val x = image.width * (5 * column + dx + 1) / 32
                    val y = image.height / 5 + image.height * (5 * row + dy) / 50
                    val pixel = image.getPixel(x, y)
                    sum += maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
                    count++
                }
                profile[row * 6 + column] += sum.toDouble() / count / 8
            }
        } finally {
            image.recycle()
        }
    }
    return profile
}

private fun distance(a: DoubleArray, b: DoubleArray): Double =
    a.indices.map { abs(a[it] - b[it]) }.average()

private fun tapSlider(device: UiDevice, name: String, fraction: Double) {
    val bounds = awaitUi(device, name).visibleBounds
    check(device.click(bounds.left + (bounds.width() * fraction).toInt(), bounds.centerY())) {
        "Could not interact with $name"
    }
}

private fun writeFixture(file: File, seconds: Int, pulse: Boolean) {
    val pcmBytes = RATE * seconds * 2
    val wav = ByteBuffer.allocate(44 + pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
    wav.put("RIFF".toByteArray()).putInt(36 + pcmBytes)
    wav.put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
    wav.putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
    wav.put("data".toByteArray()).putInt(pcmBytes)
    repeat(RATE * seconds) { i ->
        val ms = i * 1_000L / RATE
        val t = i.toDouble() / RATE
        val amplitude = if (!pulse) 0.07 else if (ms in BURST_MS until RELEASE_MS) {
            if (ms - BURST_MS < 100) 0.8 else 0.28
        } else 0.0
        val signal = 0.65 * sin(2 * PI * 80 * t) + 0.125 * (sin(2 * PI * 980 * t) + sin(2 * PI * 1_025 * t)) +
            0.10 * sin(2 * PI * 8_000 * t)
        wav.putShort((32767 * amplitude * signal).toInt().toShort())
    }
    file.writeBytes(wav.array())
}
