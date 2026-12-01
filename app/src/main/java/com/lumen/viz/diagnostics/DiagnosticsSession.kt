package com.lumen.viz.diagnostics

import android.content.Context
import android.os.Build
import android.os.StatFs
import android.util.DisplayMetrics
import com.lumen.viz.BuildConfig
import com.lumen.viz.audio.Frame
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class DiagnosticsState { IDLE, PERMISSION_PENDING, RECORDING, SAVING, SAVED, FAILED }

data class DiagnosticsStatus(
    val state: DiagnosticsState = DiagnosticsState.IDLE,
    val export: File? = null,
    val message: String? = null,
)

/**
 * Writes only bounded, derived diagnostics. Calls from audio, Compose, and GL threads enqueue
 * small records; file I/O, hashing, summaries, and ZIP creation run on the writer thread.
 */
object DiagnosticsSession {
    private const val SCHEMA_VERSION = 1
    private const val QUEUE_CAPACITY = 4096
    private const val MIN_FREE_BYTES = 64L * 1024 * 1024
    private const val MAX_LOG_BYTES = 128L * 1024 * 1024
    private val statusFlow = MutableStateFlow(DiagnosticsStatus())
    val status: StateFlow<DiagnosticsStatus> = statusFlow
    private val active = AtomicReference<Session?>(null)

    fun isActive(): Boolean = active.get()?.accepting == true
    private data class Session(
        val id: String,
        val directory: File,
        val startedWallMs: Long,
        val startedMonoNs: Long,
        val initialState: Map<String, String>,
        val queue: ArrayBlockingQueue<Item> = ArrayBlockingQueue(QUEUE_CAPACITY),
        val dropped: AtomicLong = AtomicLong(),
        val queuedBytes: AtomicLong = AtomicLong(),
        val lastAnalysisNs: AtomicLong = AtomicLong(),
        val lastRendererInputNs: AtomicLong = AtomicLong(),
        val gaps: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        @Volatile var accepting: Boolean = true,
        @Volatile var videoStarted: Boolean = false,
        @Volatile var videoFailure: String? = "Screen recording has not started",
    )

    private sealed interface Item {
        data class Line(val file: String, val text: String) : Item
        data class AudioRead(
            val monotonicNs: Long,
            val streamId: Long,
            val source: String,
            val sampleStartId: Long,
            val sampleEndId: Long,
            val sampleRate: Int,
            val channels: Int,
            val readResult: Int,
            val samples: ShortArray,
        ) : Item
        data object Finish : Item
    }

    @Synchronized
    fun start(context: Context, initialState: Map<String, String>): Boolean {
        if (active.get() != null) return false
        val root = File(context.getExternalFilesDir(null) ?: context.filesDir, "diagnostics")
        if (!root.exists() && !root.mkdirs()) {
            statusFlow.value = DiagnosticsStatus(DiagnosticsState.FAILED, message = "Could not create the diagnostics storage directory.")
            return false
        }
        val stats = StatFs(root.absolutePath)
        if (stats.availableBytes < MIN_FREE_BYTES) {
            statusFlow.value = DiagnosticsStatus(DiagnosticsState.FAILED, message = "At least 64 MB of free storage is required.")
            return false
        }
        val id = "${System.currentTimeMillis()}-${UUID.randomUUID()}"
        val directory = File(root, id)
        if (!directory.mkdirs()) {
            statusFlow.value = DiagnosticsStatus(DiagnosticsState.FAILED, message = "Could not create the diagnostics session directory.")
            return false
        }
        val session = Session(id, directory, System.currentTimeMillis(), System.nanoTime(), initialState.toMap())
        active.set(session)
        statusFlow.value = DiagnosticsStatus(DiagnosticsState.PERMISSION_PENDING, message = "Waiting for screen-recording permission.")
        Thread({ writeSession(session) }, "lumen-diagnostics-writer").apply {
            isDaemon = true
            start()
        }
        event("session_started", mapOf("sessionId" to id, "initialState" to JSONObject(initialState).toString()))
        return true
    }

    fun permissionPending() {
        if (active.get() != null) statusFlow.value = DiagnosticsStatus(
            DiagnosticsState.PERMISSION_PENDING,
            message = "Allow Android screen capture to record video. Diagnostics logging has started.",
        )
    }

    fun recording() {
        val session = active.get() ?: return
        if (statusFlow.value.state == DiagnosticsState.SAVING) return
        statusFlow.value = DiagnosticsStatus(
            DiagnosticsState.RECORDING,
            message = session.videoFailure?.let { "Screen video unavailable: $it" },
        )
        event("recording_started", mapOf("video" to session.videoStarted.toString()))
    }

    fun event(name: String, fields: Map<String, String> = emptyMap()) {
        val session = active.get() ?: return
        val now = System.nanoTime()
        val obj = JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("type", name)
            .put("wallTimeEpochMs", System.currentTimeMillis())
            .put("monotonicTimeNs", now)
            .put("elapsedSinceSessionStartNs", now - session.startedMonoNs)
            .put("clockDomain", "android_elapsed_realtime_compatible_monotonic")
            .put("timingUncertaintyNs", JSONObject.NULL)
            .put("timingUncertaintyStatus", "not_empirically_measured")
        fields.forEach { (key, value) -> obj.put(key, value) }
        enqueue(session, "events.jsonl", obj.toString())
    }

    fun recordAnalysis(frame: Frame, preset: String, settings: Map<String, String>) {
        val session = active.get() ?: return
        val now = System.nanoTime()
        val previous = session.lastAnalysisNs.get()
        if (now - previous < 100_000_000L || !session.lastAnalysisNs.compareAndSet(previous, now)) return
        val bandPeak = frame.bars.maxOrNull() ?: 0f
        val bandMean = if (frame.bars.isEmpty()) 0f else frame.bars.sum() / frame.bars.size
        val waveRms = if (frame.wave.isEmpty()) 0f else kotlin.math.sqrt(
            frame.wave.sumOf { (it - 0.5f).toDouble() * (it - 0.5f) } / frame.wave.size,
        )
        val fields = linkedMapOf(
            "analysisFrameId" to frame.frameId.toString(),
            "sampleStartId" to frame.sampleStartId.toString(),
            "sampleEndId" to frame.sampleEndId.toString(),
            "source" to frame.sourceName,
            "preset" to preset,
            "requestedFftSize" to frame.requestedFftSize.toString(),
            "effectiveFftSize" to (frame.effectiveFftSize?.toString() ?: "unavailable"),
            "sensitivity" to frame.sensitivity.toString(),
            "intensity" to frame.intensity.toString(),
            "sampleRateHz" to frame.sampleRateHz.toString(),
            "sampleCapturedAtNs" to frame.sampleCapturedAtNs.toString(),
            "sampleAgeNs" to if (frame.sampleCapturedAtNs > 0) {
                (System.nanoTime() - frame.sampleCapturedAtNs).toString()
            } else "unavailable",
            "bandMean" to bandMean.toString(),
            "bandPeak" to bandPeak.toString(),
            "waveRmsCentered" to waveRms.toString(),
            "spectrumPeak" to (frame.spectrum.maxOrNull()?.toString() ?: "unavailable"),
        )
        fields.putAll(settings)
        event("analysis_frame", fields)
    }

    fun recordRendererInput(fields: Map<String, String>) {
        val session = active.get() ?: return
        val now = System.nanoTime()
        val previous = session.lastRendererInputNs.get()
        if (now - previous < 100_000_000L || !session.lastRendererInputNs.compareAndSet(previous, now)) return
        event("renderer_input_consumed", fields)
    }

    fun recordAudioRead(
        streamId: Long,
        source: String,
        sampleStartId: Long,
        sampleEndId: Long,
        sampleRate: Int,
        channelCount: Int,
        readResult: Int,
        samples: ShortArray,
    ) {
        val session = active.get() ?: return
        val item = Item.AudioRead(
            System.nanoTime(), streamId, source, sampleStartId, sampleEndId, sampleRate,
            channelCount, readResult, samples,
        )
        val estimatedBytes = 256L
        val total = session.queuedBytes.addAndGet(estimatedBytes)
        if (!session.accepting || total > MAX_LOG_BYTES || !session.queue.offer(item)) {
            session.queuedBytes.addAndGet(-estimatedBytes)
            samples.fill(0.toShort())
            if (session.dropped.incrementAndGet() == 1L) {
                session.gaps.add(
                    if (total > MAX_LOG_BYTES) "diagnostic log size limit reached (128 MiB)"
                    else "bounded diagnostics queue overflowed",
                )
            }
        }
    }

    fun recordRender(
        frameId: Long,
        preset: String,
        renderer: String,
        startNs: Long,
        durationNs: Long,
        width: Int,
        height: Int,
        intensity: Float,
        frameCount: Long,
    ) {
        val session = active.get() ?: return
        val now = System.nanoTime()
        enqueue(
            session,
            "frame-timings.csv",
            listOf(now, frameId, preset, renderer, startNs, durationNs, width, height, intensity, frameCount)
                .joinToString(",") { csvField(it.toString()) },
        )
    }

    fun videoFile(): File? = active.get()?.let { File(it.directory, "recording.mp4") }

    fun videoStarted(width: Int, height: Int, frameRate: Int, bitrate: Int) {
        val session = active.get() ?: return
        session.videoStarted = true
        session.videoFailure = null
        event("video_started", mapOf(
            "file" to "recording.mp4",
            "measurement" to "MediaProjection virtual display",
            "widthPx" to width.toString(),
            "heightPx" to height.toString(),
            "frameRateRequestedFps" to frameRate.toString(),
            "bitrateRequestedBps" to bitrate.toString(),
            "audio" to "disabled",
        ))
    }

    fun videoStopped(reason: String? = null) {
        val session = active.get() ?: return
        val failure = if (reason == "user_stopped") session.videoFailure else reason
        session.videoFailure = failure
        if (failure != null) session.gaps.add("video: $failure")
        event("video_stopped", mapOf("reason" to (reason ?: "user_stopped")))
        if (failure != null && statusFlow.value.state != DiagnosticsState.SAVING) {
            statusFlow.value = DiagnosticsStatus(
                DiagnosticsState.RECORDING,
                message = "Screen video stopped; diagnostic logs continue: $failure",
            )
        }
    }

    fun recordDeviceState(display: DisplayMetrics, source: String, fft: Int) {
        val state = mapOf(
            "deviceManufacturer" to Build.MANUFACTURER,
            "deviceModel" to Build.MODEL,
            "androidApi" to Build.VERSION.SDK_INT.toString(),
            "abi" to Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            "appVersion" to BuildConfig.VERSION_NAME,
            "buildGitSha" to BuildConfig.GIT_SHA,
            "screenWidthPixels" to display.widthPixels.toString(),
            "screenHeightPixels" to display.heightPixels.toString(),
            "densityDpi" to display.densityDpi.toString(),
            "source" to source,
            "requestedFftSize" to fft.toString(),
        )
        event("device_state", state)
    }

    fun stop() {
        val session = active.get() ?: return
        if (statusFlow.value.state == DiagnosticsState.SAVING) return
        statusFlow.value = DiagnosticsStatus(DiagnosticsState.SAVING, message = "Finalizing the session ZIP.")
        event("session_stopping")
        session.accepting = false
        Thread({
            try {
                session.queue.put(Item.Finish)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                fail(session, "Session finalization was interrupted.")
            }
        }, "lumen-diagnostics-finish").start()
    }

    private fun enqueue(session: Session, file: String, text: String) {
        if (!session.accepting) return
        val bytes = text.toByteArray(Charsets.UTF_8).size.toLong()
        val total = session.queuedBytes.addAndGet(bytes)
        if (total > MAX_LOG_BYTES || !session.queue.offer(Item.Line(file, text))) {
            session.queuedBytes.addAndGet(-bytes)
            if (session.dropped.incrementAndGet() == 1L) {
                session.gaps.add(
                    if (total > MAX_LOG_BYTES) "diagnostic log size limit reached (128 MiB)"
                    else "bounded diagnostics queue overflowed",
                )
            }
        }
    }

    private fun writeSession(session: Session) {
        val writers = linkedMapOf<String, BufferedWriter>()
        try {
            writers["events.jsonl"] = writer(File(session.directory, "events.jsonl"))
            writers["audio-metrics.csv"] = writer(File(session.directory, "audio-metrics.csv")).also {
                it.appendLine(                "monotonic_ns,stream_id,source,sample_start_id,sample_end_id,sample_rate_hz,channels,left_rms,left_peak,right_rms,right_peak,correlation,clipped,silent,read_result_pcm_values")
            }
            writers["frame-timings.csv"] = writer(File(session.directory, "frame-timings.csv")).also {
                it.appendLine("monotonic_ns,analysis_frame_id,preset,renderer,render_start_ns,cpu_duration_ns,width_px,height_px,intensity,renderer_frame_count")
            }
            writers["visual-metrics.csv"] = writer(File(session.directory, "visual-metrics.csv")).also {
                it.appendLine("monotonic_ns,region_bounds,luminance,motion_energy,fingerprint,still_reference,availability")
                it.appendLine(",,,,,,unavailable: independent captured-pixel analysis is not implemented")
            }
            File(session.directory, "screenshots").mkdirs()
            File(session.directory, "screenshots/README.txt").writeText(
                "Transition screenshots are not captured by schema version $SCHEMA_VERSION.\n",
            )
            while (true) {
                when (val item = session.queue.take()) {
                    is Item.Line -> writers[item.file]?.appendLine(item.text)
                    is Item.AudioRead -> writers["audio-metrics.csv"]?.appendLine(audioMetricsCsv(item))
                    Item.Finish -> break
                }
            }
            writers.values.forEach(BufferedWriter::close)
            val statusReason = session.videoFailure ?: if (session.videoStarted) null else "Screen video unavailable."
            val captureComplete = session.videoStarted && statusReason == null &&
                session.dropped.get() == 0L && session.gaps.isEmpty()
            val summary = JSONObject()
                .put("schemaVersion", SCHEMA_VERSION)
                .put("sessionId", session.id)
                .put("status", "partial")
                .put("captureStatus", if (captureComplete) "complete" else "partial")
                .put("startedEpochMs", session.startedWallMs)
                .put("stoppedEpochMs", System.currentTimeMillis())
                .put("observedPresetFrameMetrics", frameSummary(File(session.directory, "frame-timings.csv"), session.videoStarted))
                .put("videoEnabled", session.videoStarted)
                .put("videoMissingReason", statusReason ?: JSONObject.NULL)
                .put("droppedQueuedRecords", session.dropped.get())
                .put("gaps", JSONArray(session.gaps))
                .put("capabilities", JSONArray(listOf(
                    "monotonic_event_timestamps",
                    "capture_read_channel_metrics_when_audio_record_is_active",
                    "analysis_frame_to_renderer_frame_join_ids",
                    "MediaProjection_screen_video_when_permission_granted",
                    "visual_metrics_unavailable",
                )))
                .put("unavailableEvidence", JSONArray(listOf(
                    "GPU execution duration and hardware presentation timestamps are not exposed by this build.",
                    "First encoded-frame arrival, encoder PTS mapping, transition screenshots, independent pixel-region motion analysis, and audio-visible correlation are not implemented.",
                    "AudioPlaybackCapture/Visualizer-derived FILE and INTERNAL metrics are not equivalent to raw route loopback.",
                    "Thermal, power, and route-specific volume data are not yet sampled.",
                    "Clock calibration uncertainty has not been empirically measured.",
                )))
            File(session.directory, "summary.json").writeText(summary.toString(2))
            File(session.directory, "summary.txt").writeText(
                "Lumen diagnostics session ${session.id}\n" +
                    "Capture complete: $captureComplete\n" +
                    "Video: ${if (session.videoStarted) "recorded" else "unavailable"}\n" +
                    "Dropped queued records: ${session.dropped.get()}\n" +
                    "Unavailable evidence is listed in summary.json.\n",
            )
            writeManifest(session, statusReason)
            val zip = File(session.directory.parentFile, "${session.id}.zip")
            val temporaryZip = File(session.directory.parentFile, "${session.id}.zip.tmp")
            val estimatedBytes = session.directory.walkTopDown().filter(File::isFile).sumOf { it.length() }
            val availableBytes = StatFs(session.directory.parentFile!!.absolutePath).availableBytes
            if (availableBytes < estimatedBytes + 8L * 1024 * 1024) {
                throw java.io.IOException("Not enough free storage to package the session; source files were retained.")
            }
            ZipOutputStream(FileOutputStream(temporaryZip)).use { output ->
                session.directory.walkTopDown().filter(File::isFile).forEach { file ->
                    val name = file.relativeTo(session.directory).invariantSeparatorsPath
                    output.putNextEntry(ZipEntry(name))
                    file.inputStream().use { it.copyTo(output) }
                    output.closeEntry()
                }
            }
            if (!temporaryZip.renameTo(zip)) {
                temporaryZip.delete()
                throw java.io.IOException("Could not finalize the session ZIP; source files were retained.")
            }
            statusFlow.value = DiagnosticsStatus(
                DiagnosticsState.SAVED,
                export = zip,
                message = if (captureComplete) "Session ZIP saved; see summary for unavailable measurements." else
                    "Session saved with partial or missing evidence; see summary.json.",
            )
            active.compareAndSet(session, null)
        } catch (e: Exception) {
            writers.values.forEach { runCatching { it.close() } }
            File(session.directory.parentFile, "${session.id}.zip.tmp").delete()
            fail(session, "Could not finalize diagnostics ZIP: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun writeManifest(session: Session, videoReason: String?) {
        val files = JSONArray()
        session.directory.walkTopDown().filter(File::isFile).forEach { file ->
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            files.put(JSONObject()
                .put("path", file.relativeTo(session.directory).invariantSeparatorsPath)
                .put("sha256", digest.digest().joinToString("") { "%02x".format(it) })
                .put("bytes", file.length()))
        }
        val captureComplete = session.videoStarted && videoReason == null && session.dropped.get() == 0L && session.gaps.isEmpty()
        val manifest = JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("sessionId", session.id)
            .put("status", "partial")
            .put("captureStatus", if (captureComplete) "complete" else "partial")
            .put("startedEpochMs", session.startedWallMs)
            .put("stoppedEpochMs", System.currentTimeMillis())
            .put("clock", JSONObject()
                .put("domain", "System.nanoTime monotonic clock")
                .put("startMonotonicNs", session.startedMonoNs)
                .put("startWallEpochMs", session.startedWallMs)
                .put("calibrationUncertaintyNs", JSONObject.NULL)
                .put("calibrationUncertaintyStatus", "not_empirically_measured"))
            .put("initialState", JSONObject(session.initialState))
            .put("device", JSONObject()
                .put("manufacturer", Build.MANUFACTURER)
                .put("model", Build.MODEL)
                .put("api", Build.VERSION.SDK_INT)
                .put("abi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
                .put("appVersion", BuildConfig.VERSION_NAME)
                .put("gitSha", BuildConfig.GIT_SHA))
            .put("videoMissingReason", videoReason ?: JSONObject.NULL)
            .put("droppedQueuedRecords", session.dropped.get())
            .put("gaps", JSONArray(session.gaps))
            .put("files", files)
        File(session.directory, "manifest.json").writeText(manifest.toString(2))
    }

    private fun writer(file: File) =
        BufferedWriter(OutputStreamWriter(FileOutputStream(file), Charsets.UTF_8))

    private fun audioMetricsCsv(item: Item.AudioRead): String {
        val channels = item.channels.coerceAtLeast(1)
        val frames = item.samples.size / channels
        if (frames == 0) {
            item.samples.fill(0.toShort())
            return ""
        }
        var leftSquares = 0.0
        var rightSquares = 0.0
        var leftSum = 0.0
        var rightSum = 0.0
        var cross = 0.0
        var leftPeak = 0f
        var rightPeak = 0f
        for (frame in 0 until frames) {
            val left = item.samples[frame * channels] / 32768f
            val right = if (channels > 1) item.samples[frame * channels + 1] / 32768f else 0f
            leftSquares += left * left
            leftSum += left
            leftPeak = maxOf(leftPeak, kotlin.math.abs(left))
            if (channels > 1) {
                rightSquares += right * right
                rightSum += right
                cross += left * right
                rightPeak = maxOf(rightPeak, kotlin.math.abs(right))
            }
        }
        val divisor = frames.toDouble()
        val leftMean = leftSum / divisor
        val rightMean = rightSum / divisor
        val leftVariance = (leftSquares / divisor - leftMean * leftMean).coerceAtLeast(0.0)
        val rightVariance = (rightSquares / divisor - rightMean * rightMean).coerceAtLeast(0.0)
        val correlation = if (channels > 1 && leftVariance > 0.0 && rightVariance > 0.0) {
            ((cross / divisor - leftMean * rightMean) / kotlin.math.sqrt(leftVariance * rightVariance)).toFloat()
        } else null
        val silentThreshold = 40f / 32768f
        val leftRms = kotlin.math.sqrt(leftSquares / divisor).toFloat()
        val rightRms = if (channels > 1) kotlin.math.sqrt(rightSquares / divisor).toFloat() else null
        val row = listOf(
            item.monotonicNs, item.streamId, item.source, item.sampleStartId, item.sampleEndId,
            item.sampleRate, channels, leftRms, leftPeak,
            rightRms ?: "", if (channels > 1) rightPeak else "",
            correlation ?: "", leftPeak >= 0.999f || rightPeak >= 0.999f,
            leftPeak < silentThreshold && (channels == 1 || rightPeak < silentThreshold),
            item.readResult,
        ).joinToString(",") { csvField(it.toString()) }
        item.samples.fill(0)
        return row
    }

    private fun csvField(value: String): String {
        val normalized = value.replace('\r', ' ').replace('\n', ' ')
        return if (normalized.any { it == ',' || it == '"' }) {
            "\"${normalized.replace("\"", "\"\"")}\""
        } else normalized
    }

    private fun parseCsvLine(line: String): List<String> {
        val values = mutableListOf<String>()
        val value = StringBuilder()
        var quoted = false
        var index = 0
        while (index < line.length) {
            val char = line[index]
            when {
                char == '"' && quoted && index + 1 < line.length && line[index + 1] == '"' -> {
                    value.append('"')
                    index++
                }
                char == '"' -> quoted = !quoted
                char == ',' && !quoted -> {
                    values.add(value.toString())
                    value.setLength(0)
                }
                else -> value.append(char)
            }
            index++
        }
        values.add(value.toString())
        return values
    }

    private fun frameSummary(file: File, videoEnabled: Boolean): JSONArray {
        data class Frames(
            val durations: MutableList<Long> = mutableListOf(),
            var firstNs: Long = Long.MAX_VALUE,
            var lastNs: Long = 0,
            var renderer: String = "unavailable",
        )
        val groups = linkedMapOf<String, Frames>()
        if (file.isFile) {
            file.useLines { lines ->
                lines.drop(1).forEach { line ->
                    val columns = parseCsvLine(line)
                    if (columns.size < 10) return@forEach
                    val time = columns[0].toLongOrNull() ?: return@forEach
                    val duration = columns[5].toLongOrNull() ?: return@forEach
                    val preset = columns[2]
                    val stats = groups.getOrPut(preset) { Frames() }
                    stats.durations.add(duration)
                    stats.firstNs = minOf(stats.firstNs, time)
                    stats.lastNs = maxOf(stats.lastNs, time)
                    stats.renderer = columns[3]
                }
            }
        }
        fun percentile(values: List<Long>, fraction: Double): Long {
            if (values.isEmpty()) return 0
            return values.sorted()[(fraction * (values.size - 1)).toInt()]
        }
        return JSONArray().apply {
            groups.forEach { (preset, stats) ->
                val durations = stats.durations
                val elapsed = stats.lastNs - stats.firstNs
                put(JSONObject()
                    .put("preset", preset)
                    .put("renderer", stats.renderer)
                    .put("validFrameCount", durations.size)
                    .put("estimatedRenderCallbackFps", if (elapsed > 0) durations.size * 1_000_000_000.0 / elapsed else JSONObject.NULL)
                    .put("cpuRenderDurationP50Ns", percentile(durations, 0.50))
                    .put("cpuRenderDurationP95Ns", percentile(durations, 0.95))
                    .put("cpuRenderDurationP99Ns", percentile(durations, 0.99))
                    .put("cpuRenderDurationMaxNs", durations.maxOrNull() ?: 0)
                    .put("measurement", "CPU duration around renderer draw submission; not a presentation timestamp")
                    .put("videoEnabled", videoEnabled))
            }
        }
    }

    private fun fail(session: Session, message: String) {
        statusFlow.value = DiagnosticsStatus(DiagnosticsState.FAILED, message = message)
        active.compareAndSet(session, null)
    }
}
