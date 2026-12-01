package com.lumen.viz

import android.Manifest
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.lumen.viz.model.VizMode
import java.io.File
import kotlin.math.abs
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain

class AudioRenderingTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)
    ).around(compose)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val device = UiDevice.getInstance(instrumentation)
    private val output by lazy {
        val root = checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        File(root, "lumen-ci").apply {
            check(mkdirs() || isDirectory) { "Cannot write test artifacts to $this" }
        }
    }

    @Test
    fun microphone() = sweep("mic", "Use microphone")

    @Test
    fun playbackCapture() = sweep("capture", "Internal audio") {
        val button = device.wait(
            Until.findObject(By.res("com.android.systemui", "button_start_now")), 5_000,
        ) ?: device.wait(
            Until.findObject(By.res("android", "button1").text("Start now")), 3_000,
        ) ?: device.wait(Until.findObject(By.text("Start now")), 3_000)
        checkNotNull(button) { "Android MediaProjection approval dialog did not appear" }.click()
        check(device.wait(Until.hasObject(By.pkg("com.lumen.viz")), 5_000)) {
            "Lumen did not resume after MediaProjection approval"
        }
    }

    private fun sweep(source: String, sourceButton: String, consent: () -> Unit = {}) {
        check(android.os.Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a") {
            "Expected an ARM64 guest, got ${android.os.Build.SUPPORTED_ABIS.joinToString()}"
        }
        val expectedHz = checkNotNull(arguments.getString("refreshHz")).toInt()
        assertDisplay(expectedHz)
        // Let the intro expire, then reveal the toolbar and select the real source.
        SystemClock.sleep(5_500)
        showToolbar(sourceButton)
        compose.onNodeWithContentDescription(sourceButton).performClick()
        consent()

        val failures = mutableListOf<String>()
        for (preset in VizMode.entries) {
            val report = JSONObject().put("source", source).put("preset", preset.label)
                .put("requested_hz", expectedHz).put("status", "failed")
            val name = "${source}_${preset.name.lowercase()}"
            try {
                showToolbar(sourceButton)
                compose.onNodeWithText(preset.label).performScrollTo().performClick()
                if (compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Enter fullscreen"))
                        .fetchSemanticsNodes().isNotEmpty()) {
                    compose.onNodeWithContentDescription("Enter fullscreen").performClick()
                }
                device.click(device.displayWidth / 2, device.displayHeight / 2)
                SystemClock.sleep(900)
                val nativeSurface = preset == VizMode.REFLECTIONS
                report.put("active_hz", assertDisplay(expectedHz))
                val audio = instrumentation.targetContext.getSystemService(AudioManager::class.java)
                val mediaVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                val maxMediaVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                report.put("media_volume", mediaVolume).put("max_media_volume", maxMediaVolume)
                check(mediaVolume == maxMediaVolume) {
                    "Expected maximum media volume, got $mediaVolume/$maxMediaVolume"
                }
                saveScreenshot("${name}_start.png")
                val measurement = measure(nativeSurface, report)
                saveScreenshot("${name}_end.png")
                report.put("status", "passed")
                android.util.Log.i("LumenCi", "${preset.label} $source: $measurement FPS")
            } catch (failure: AssertionError) {
                recordFailure(name, failure, report, failures)
            } catch (failure: Exception) {
                recordFailure(name, failure, report, failures)
            } finally {
                File(output, "$name.json").writeText(report.toString(2))
            }
        }
        check(failures.isEmpty()) { failures.joinToString("\n") }
    }

    private fun recordFailure(name: String, failure: Throwable, report: JSONObject, failures: MutableList<String>) {
        val message = failure.message ?: failure.javaClass.simpleName
        failures += "$name: $message"
        report.put("error", message)
        runCatching { saveScreenshot("${name}_failure.png") }
    }

    private fun assertDisplay(expectedHz: Int): Float {
        var activeHz = 0f
        compose.activityRule.scenario.onActivity { activity ->
            val mode = checkNotNull(activity.display).mode
            check(mode.physicalWidth == 1264 && mode.physicalHeight == 2780) {
                "Expected 1264x2780 panel, got ${mode.physicalWidth}x${mode.physicalHeight}"
            }
            check(activity.resources.displayMetrics.densityDpi == 476) {
                "Expected 476 dpi, got ${activity.resources.displayMetrics.densityDpi}"
            }
            activeHz = mode.refreshRate
        }
        check(abs(activeHz - expectedHz) < 1f) { "Requested ${expectedHz}Hz but Android reports ${activeHz}Hz" }
        return activeHz
    }

    private fun showToolbar(sourceButton: String) {
        repeat(3) {
            if (compose.onAllNodes(androidx.compose.ui.test.hasContentDescription(sourceButton))
                    .fetchSemanticsNodes().isNotEmpty()) return
            device.click(device.displayWidth / 2, device.displayHeight / 2)
            SystemClock.sleep(300)
        }
        compose.onNodeWithContentDescription(sourceButton).assertExists()
    }

    private fun measure(nativeSurface: Boolean, report: JSONObject): Double {
        val layers = shell("dumpsys SurfaceFlinger --list").lineSequence()
            .filter { it.contains("com.lumen.viz") && it.contains("MainActivity") && it.contains("BLAST") }
            .filter { it.contains("SurfaceView") == nativeSurface }.toList()
        check(layers.isNotEmpty()) { "Lumen compositor layer missing (SurfaceView=$nativeSurface)" }
        val presentTimes = layers.associateWith { sortedSetOf<Long>() }
        val start = System.nanoTime()
        val observationNanos = (checkNotNull(arguments.getString("fixtureSeconds")).toLong() + 3) * 1_000_000_000L
        var quietPeak = 1f
        var loudPeak = 0f
        // Sample the AudioRecord directly and drain SurfaceFlinger's bounded frame history.
        while (System.nanoTime() - start < observationNanos) {
            val peak = compose.activity.recordedPeak()
            quietPeak = minOf(quietPeak, peak)
            loudPeak = maxOf(loudPeak, peak)
            for ((layer, times) in presentTimes) {
                val escaped = layer.replace("'", "'\\''")
                shell("dumpsys SurfaceFlinger --latency '$escaped'").lineSequence().drop(1).forEach { row ->
                    val columns = row.trim().split(Regex("\\s+"))
                    val timestamp = columns.getOrNull(1)?.toLongOrNull()
                    if (timestamp != null && timestamp > start && timestamp != Long.MAX_VALUE) times.add(timestamp)
                }
            }
            SystemClock.sleep(100)
        }
        report.put("quiet_pcm_peak", quietPeak.toDouble()).put("loud_pcm_peak", loudPeak.toDouble())
        val (layer, frames) = presentTimes.maxBy { it.value.size }
        report.put("surface", layer).put("presented_frames", frames.size)
        check(frames.size >= 2) { "Insufficient SurfaceFlinger presentation timestamps" }
        val intervals = frames.zipWithNext { previous, next -> (next - previous) / 1e6 }.sorted()
        val fps = (frames.size - 1) * 1e9 / (frames.last() - frames.first())
        report.put("presented_fps", fps)
            .put("frame_ms_p50", intervals[intervals.lastIndex / 2])
            .put("frame_ms_p95", intervals[kotlin.math.ceil(intervals.size * 0.95).toInt() - 1])
            .put("frame_ms_max", intervals.last())
        check(quietPeak < 0.035f && loudPeak > 0.08f && loudPeak > quietPeak * 4) {
            "Expected distinct silence and tone in AudioRecord, observed peaks $quietPeak/$loudPeak"
        }
        check(compose.onAllNodes(androidx.compose.ui.test.hasText("Could not render the MilkDrop preset."))
            .fetchSemanticsNodes().isEmpty()) { "The MilkDrop renderer reported a failure" }
        return fps
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun saveScreenshot(name: String) {
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(output, name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }
}
