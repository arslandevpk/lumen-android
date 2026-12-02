package com.lumen.viz.diagnostics

import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.sqrt

internal object VisualEvidence {
    private const val INTERVAL_US = 100_000L
    private const val MAX_FRAMES = 3600
    private const val SCREENSHOT_TOLERANCE_US = 300_000L
    private const val GRID = 3
    private val workerBusy = AtomicBoolean()

    private data class Switch(val ns: Long, val preset: String)
    private data class Audio(val ns: Long, val stream: String, val source: String, val rms: Double)
    private data class Pairing(val audio: Double, val motion: Double)
    private data class Group(val epoch: Int, val preset: String, val stream: String, val source: String, val region: Int)

    fun analyzeForExport(
        directory: File, videoStartNs: Long?, initialPreset: String, onProgress: (Int, Int) -> Unit,
    ): JSONObject {
        if (videoStartNs == null || !File(directory, "recording.mp4").isFile) {
            return JSONObject().put("reason", "Screen video unavailable")
        }
        if (!workerBusy.compareAndSet(false, true)) {
            return JSONObject().put("reason", "A previous screen decoder is still closing")
        }
        // Keep decoder outputs outside the session so ZIP creation can continue on timeout.
        val staging = File(directory.parentFile, "${directory.name}.visual-work")
        val result = CompletableFuture<JSONObject>()
        val worker = Thread({
            try {
                check(staging.mkdir()) { "Could not create visual analysis workspace" }
                val evidence = analyze(directory, staging, videoStartNs, initialPreset, onProgress)
                if (!result.complete(evidence)) staging.deleteRecursively()
            } catch (error: Throwable) {
                staging.deleteRecursively()
                result.completeExceptionally(error)
            } finally {
                workerBusy.set(false)
            }
        }, "lumen-diagnostics-visual").apply {
            isDaemon = true
            start()
        }
        return try {
            val evidence = result.get(55, TimeUnit.SECONDS)
            staging.listFiles().orEmpty().forEach { file ->
                check(file.renameTo(File(directory, file.name))) { "Could not save ${file.name}" }
            }
            staging.delete()
            evidence
        } catch (timeout: TimeoutException) {
            if (result.completeExceptionally(timeout)) worker.interrupt() else staging.deleteRecursively()
            JSONObject().put("reason", "Screen decoder timed out. Original MP4 and audio were retained")
        } catch (interrupted: InterruptedException) {
            if (result.completeExceptionally(interrupted)) worker.interrupt() else staging.deleteRecursively()
            Thread.currentThread().interrupt()
            JSONObject().put("reason", "Screen analysis was interrupted")
        } catch (error: Exception) {
            staging.deleteRecursively()
            JSONObject().put("reason", "Visual analysis failed: ${error.cause?.message ?: error.message}")
        }
    }

    private fun analyze(
        directory: File, output: File, videoStartNs: Long, initialPreset: String, onProgress: (Int, Int) -> Unit,
    ): JSONObject {
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(40)
        val video = File(directory, "recording.mp4")
        val switches = mutableListOf<Switch>()
        File(directory, "events.jsonl").forEachLine {
            val event = JSONObject(it)
            if (event.optString("type") == "preset_changed") {
                switches.add(Switch(event.getLong("monotonicTimeNs"), event.getString("preset")))
            }
        }
        switches.sortBy { it.ns }
        val audio = File(directory, "audio-metrics.csv").useLines { lines ->
            lines.drop(1).mapNotNull { line ->
                val columns = DiagnosticsSession.parseCsvLine(line)
                val ns = columns.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
                val left = columns.getOrNull(7)?.toDoubleOrNull() ?: return@mapNotNull null
                val right = columns.getOrNull(9)?.toDoubleOrNull()
                Audio(ns, columns[1], columns[2], if (right == null) left else sqrt((left * left + right * right) / 2))
            }.sortedBy { it.ns }.toList()
        }
        val pts = videoTimestamps(video)
        if (pts.isEmpty()) return JSONObject().put("reason", "No video sample timestamps")
        val screenshots = File(output, "screenshots").apply { mkdirs() }
        val screenshotTargets = transitionTargets(pts.take(MAX_FRAMES), switches, videoStartNs)
        val paired = linkedMapOf<Group, MutableList<Pairing>>()
        val saved = mutableSetOf<String>()
        var failures = 0
        var timeLimitReached = false
        var previous: IntArray? = null
        var previousNs = Long.MIN_VALUE
        var previousEpoch = -1
        var decoded = 0
        var matchedIndex = 0
        var switchIndex = 0
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(video.absolutePath)
            File(output, "frame-brightness.csv").bufferedWriter().use { brightness ->
                brightness.appendLine("video_pts_us,estimated_monotonic_ns,preset_epoch,mean_luma_normalized,peak_luma_normalized")
                File(output, "visual-metrics.csv").bufferedWriter().use { csv ->
                    csv.appendLine("video_pts_us,estimated_monotonic_ns,preset_epoch,region,x0,y0,x1,y1,mean_luminance,motion_energy,fingerprint,peak_luma_normalized")
                    val samples = pts.take(MAX_FRAMES)
                    for ((index, timestamp) in samples.withIndex()) {
                        if (Thread.currentThread().isInterrupted || System.nanoTime() >= deadlineNs) {
                            timeLimitReached = true
                            break
                        }
                        if (index % 5 == 0) onProgress(index, samples.size)
                        val ns = videoStartNs + (timestamp - pts.first()) * 1000
                        while (switchIndex < switches.size && switches[switchIndex].ns <= ns) switchIndex++
                        while (matchedIndex + 1 < audio.size &&
                            abs(audio[matchedIndex + 1].ns - ns) <= abs(audio[matchedIndex].ns - ns)
                        ) matchedIndex++
                        val match = audio.getOrNull(matchedIndex)?.takeIf { abs(it.ns - ns) <= INTERVAL_US * 1000 }
                        val before = previous?.takeIf {
                            switchIndex == previousEpoch && ns - previousNs <= INTERVAL_US * 2_000
                        }
                        val preset = switches.getOrNull(switchIndex - 1)?.preset ?: initialPreset
                        val frame = retriever.getScaledFrameAtTime(
                            timestamp, MediaMetadataRetriever.OPTION_CLOSEST, 320, 320,
                        )
                        if (frame == null) {
                            failures++
                            continue
                        }
                        try {
                            val pixels = measure(frame, before, timestamp, ns, switchIndex, csv, brightness) { region, motion ->
                                if (match != null) {
                                    val key = Group(switchIndex, preset, match.stream, match.source, region)
                                    paired.getOrPut(key) { mutableListOf() }.add(Pairing(match.rms, motion))
                                }
                            }
                            previous = pixels
                            previousNs = ns
                            previousEpoch = switchIndex
                            decoded++
                            for (name in screenshotTargets[timestamp].orEmpty()) {
                                val image = File(screenshots, "$name-$timestamp.jpg")
                                if (image.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 90, it) }) {
                                    saved.add(name)
                                } else {
                                    image.delete()
                                }
                            }
                        } finally {
                            frame.recycle()
                        }
                    }
                }
            }
        } finally {
            retriever.release()
        }
        var correlations = 0
        File(output, "audio-visible-correlation.csv").bufferedWriter().use { csv ->
            csv.appendLine("preset_epoch,preset,stream_id,source,region,paired_samples,pearson_r,availability")
            paired.forEach { (group, values) ->
                val coefficient = pearson(values)
                if (coefficient != null) correlations++
                csv.appendLine(listOf(group.epoch, group.preset, group.stream, group.source, group.region,
                    values.size, coefficient ?: "", if (coefficient == null) "insufficient_variation_or_samples" else "estimated_alignment").joinToString(","))
            }
        }
        return JSONObject()
            .put("decodedFrames", decoded)
            .put("decodeFailures", failures)
            .put("analysisTimeLimitReached", timeLimitReached)
            .put("samplingCapped", pts.size > MAX_FRAMES)
            .put("regionGrid", "3x3 full captured display; UI and overlays may contribute")
            .put("presetSwitchEvents", switches.size)
            .put("transitionScreenshots", saved.size)
            .put("transitionScreenshotTargetsInVideo", screenshotTargets.values.sumOf { it.size })
            .put("correlationsComputed", correlations)
            .put("alignment", "Estimated: first video PTS anchored at MediaRecorder.start return; offset and drift unmeasured")
            .put("audioMetric", "Captured PCM channel RMS per AudioRecord read; nearest read within 100 ms")
            .put("visualMetric", "Mean absolute luma change between consecutive sampled frames")
            .put("brightnessMetric", "Mean and peak normalized 8-bit decoded screen-video luma, per frame and tile; not panel nits")
    }

    private fun transitionTargets(
        pts: List<Long>, switches: List<Switch>, videoStartNs: Long,
    ): Map<Long, List<String>> {
        val targets = mutableMapOf<Long, MutableList<String>>()
        switches.forEachIndexed { index, change ->
            val eventPts = pts.first() + (change.ns - videoStartNs) / 1000
            if (eventPts !in pts.first()..pts.last()) return@forEachIndexed
            for ((label, offset) in listOf("before" to -200_000L, "near" to 0L, "after" to 200_000L)) {
                val target = eventPts + offset
                val selected = pts.asSequence()
                    .filter { abs(it - target) <= SCREENSHOT_TOLERANCE_US }
                    .filter { label != "before" || it < eventPts }
                    .filter { label != "after" || it > eventPts }
                    .minByOrNull { abs(it - target) } ?: continue
                targets.getOrPut(selected) { mutableListOf() }.add("preset-${index + 1}-$label")
            }
        }
        return targets
    }

    private fun videoTimestamps(video: File): List<Long> {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(video.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return emptyList()
            extractor.selectTrack(track)
            val samples = mutableListOf<Long>()
            var next = Long.MIN_VALUE
            while (extractor.sampleTime >= 0 && samples.size <= MAX_FRAMES) {
                val pts = extractor.sampleTime
                if (pts >= next) {
                    samples.add(pts)
                    next = pts + INTERVAL_US
                }
                if (!extractor.advance()) break
            }
            samples
        } finally {
            extractor.release()
        }
    }

    private fun measure(
        frame: Bitmap, previous: IntArray?, pts: Long, ns: Long, epoch: Int,
        csv: Appendable, brightness: Appendable, motionMeasured: (Int, Double) -> Unit,
    ): IntArray {
        val w = frame.width
        val h = frame.height
        val luma = IntArray(w * h)
        frame.getPixels(luma, 0, w, 0, 0, w, h)
        for (i in luma.indices) {
            val rgb = luma[i]
            luma[i] = (54 * (rgb shr 16 and 255) + 183 * (rgb shr 8 and 255) + 19 * (rgb and 255)) shr 8
        }
        val frameMean = luma.average() / 255.0
        val framePeak = (luma.maxOrNull() ?: 0) / 255.0
        brightness.appendLine(listOf(pts, ns, epoch, frameMean, framePeak).joinToString(","))
        for (row in 0 until GRID) for (column in 0 until GRID) {
            val region = row * GRID + column
            val x0 = w * column / GRID
            val x1 = w * (column + 1) / GRID
            val y0 = h * row / GRID
            val y1 = h * (row + 1) / GRID
            val checksum = CRC32()
            var sum = 0L
            var peak = 0
            var change = 0L
            for (y in y0 until y1) for (x in x0 until x1) {
                val index = y * w + x
                val value = luma[index]
                checksum.update(value)
                sum += value
                peak = maxOf(peak, value)
                if (previous?.size == luma.size) change += abs(value - previous[index])
            }
            val scale = (x1 - x0) * (y1 - y0) * 255.0
            val motion = if (previous?.size == luma.size) change / scale else null
            csv.appendLine(listOf(pts, ns, epoch, region, x0, y0, x1, y1,
                sum / scale, motion ?: "", checksum.value.toString(16), peak / 255.0).joinToString(","))
            if (motion != null) motionMeasured(region, motion)
        }
        return luma
    }

    private fun pearson(values: List<Pairing>): Double? {
        if (values.size < 10) return null
        val audioMean = values.map { it.audio }.average()
        val motionMean = values.map { it.motion }.average()
        var covariance = 0.0
        var audioVariance = 0.0
        var motionVariance = 0.0
        for ((audio, motion) in values) {
            val x = audio - audioMean
            val y = motion - motionMean
            covariance += x * y
            audioVariance += x * x
            motionVariance += y * y
        }
        if (audioVariance <= 0 || motionVariance <= 0) return null
        return (covariance / sqrt(audioVariance * motionVariance)).coerceIn(-1.0, 1.0)
    }
}
