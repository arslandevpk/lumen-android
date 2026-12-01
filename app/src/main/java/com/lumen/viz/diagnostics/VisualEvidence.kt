package com.lumen.viz.diagnostics

import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import org.json.JSONObject
import java.io.File
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.sqrt

internal object VisualEvidence {
    private const val INTERVAL_US = 100_000L
    private const val MAX_FRAMES = 3600
    private const val SCREENSHOT_TOLERANCE_NS = 70_000_000L
    private const val GRID = 3

    private data class Switch(val ns: Long, val preset: String)
    private data class Audio(val ns: Long, val stream: String, val source: String, val rms: Double)
    private data class Pairing(val audio: Double, val motion: Double)
    private data class Group(val epoch: Int, val preset: String, val stream: String, val source: String, val region: Int)

    fun analyze(directory: File, videoStartNs: Long?, initialPreset: String): JSONObject {
        val video = File(directory, "recording.mp4")
        if (videoStartNs == null || !video.isFile) return JSONObject().put("reason", "Screen video unavailable")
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
        val screenshots = File(directory, "screenshots").apply { mkdirs() }
        val paired = linkedMapOf<Group, MutableList<Pairing>>()
        val saved = mutableSetOf<String>()
        var failures = 0
        var previous: IntArray? = null
        var previousNs = Long.MIN_VALUE
        var previousEpoch = -1
        var decoded = 0
        var matchedIndex = 0
        var switchIndex = 0
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(video.absolutePath)
            File(directory, "visual-metrics.csv").bufferedWriter().use { csv ->
                csv.appendLine("video_pts_us,estimated_monotonic_ns,preset_epoch,region,x0,y0,x1,y1,mean_luminance,motion_energy,fingerprint")
                for (timestamp in pts.take(MAX_FRAMES)) {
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
                        val pixels = measure(frame, before, timestamp, ns, switchIndex, csv) { region, motion ->
                            if (match != null) {
                                val key = Group(switchIndex, preset, match.stream, match.source, region)
                                paired.getOrPut(key) { mutableListOf() }.add(Pairing(match.rms, motion))
                            }
                        }
                        previous = pixels
                        previousNs = ns
                        previousEpoch = switchIndex
                        decoded++
                        for (index in (switchIndex - 1)..switchIndex) {
                            val change = switches.getOrNull(index) ?: continue
                            val offset = ns - change.ns
                            val targets = listOf("before" to -200_000_000L, "near" to 0L, "after" to 200_000_000L)
                            for ((label, targetNs) in targets) {
                                if (abs(offset - targetNs) > SCREENSHOT_TOLERANCE_NS) continue
                                val name = "preset-${index + 1}-$label"
                                if (name in saved) continue
                                val image = File(screenshots, "$name-$timestamp.jpg")
                                if (image.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 90, it) }) {
                                    saved.add(name)
                                } else {
                                    image.delete()
                                }
                            }
                        }
                    } finally {
                        frame.recycle()
                    }
                }
            }
        } finally {
            retriever.release()
        }
        var correlations = 0
        File(directory, "audio-visible-correlation.csv").bufferedWriter().use { csv ->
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
            .put("samplingCapped", pts.size > MAX_FRAMES)
            .put("regionGrid", "3x3 full captured display; UI and overlays may contribute")
            .put("presetSwitchEvents", switches.size)
            .put("transitionScreenshots", saved.size)
            .put("correlationsComputed", correlations)
            .put("alignment", "Estimated: first video PTS anchored at MediaRecorder.start return; offset and drift unmeasured")
            .put("audioMetric", "Captured PCM channel RMS per AudioRecord read; nearest read within 100 ms")
            .put("visualMetric", "Mean absolute luma change between consecutive sampled frames")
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
        csv: Appendable, motionMeasured: (Int, Double) -> Unit,
    ): IntArray {
        val w = frame.width
        val h = frame.height
        val luma = IntArray(w * h)
        frame.getPixels(luma, 0, w, 0, 0, w, h)
        for (i in luma.indices) {
            val rgb = luma[i]
            luma[i] = (54 * (rgb shr 16 and 255) + 183 * (rgb shr 8 and 255) + 19 * (rgb and 255)) shr 8
        }
        for (row in 0 until GRID) for (column in 0 until GRID) {
            val region = row * GRID + column
            val x0 = w * column / GRID
            val x1 = w * (column + 1) / GRID
            val y0 = h * row / GRID
            val y1 = h * (row + 1) / GRID
            val checksum = CRC32()
            var sum = 0L
            var change = 0L
            for (y in y0 until y1) for (x in x0 until x1) {
                val index = y * w + x
                val value = luma[index]
                checksum.update(value)
                sum += value
                if (previous?.size == luma.size) change += abs(value - previous[index])
            }
            val scale = (x1 - x0) * (y1 - y0) * 255.0
            val motion = if (previous?.size == luma.size) change / scale else null
            csv.appendLine(listOf(pts, ns, epoch, region, x0, y0, x1, y1,
                sum / scale, motion ?: "", checksum.value.toString(16)).joinToString(","))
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
