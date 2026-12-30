package com.lumen.viz.diagnostics

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.media.AudioFormat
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.tukaani.xz.LZMA2Options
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
 * Writes bounded diagnostics and optional, explicitly requested PCM WAV segments. Calls from
 * audio, Compose, and GL threads enqueue records; file I/O and signal analysis run on a worker.
 */
object DiagnosticsSession {
    private const val SCHEMA_VERSION = 2
    private const val QUEUE_CAPACITY = 4096
    private const val MIN_FREE_BYTES = 64L * 1024 * 1024
    private const val MAX_LOG_BYTES = 128L * 1024 * 1024
    private const val MAX_QUEUED_BYTES = 16L * 1024 * 1024
    private const val MAX_CAPTURED_AUDIO_BYTES = 256L * 1024 * 1024
    private const val MIN_AUDIO_FREE_BYTES = 16L * 1024 * 1024
    private const val MAX_AUDIO_GAP_RECORDS = 2048
    private val statusFlow = MutableStateFlow(DiagnosticsStatus())
    val status: StateFlow<DiagnosticsStatus> = statusFlow
    private val active = AtomicReference<Session?>(null)

    fun isActive(): Boolean = active.get()?.accepting == true
    internal fun activeSessionId(): String? = active.get()?.takeIf { it.accepting }?.id

    internal fun reportHdrOutput(fields: Map<String, String>) {
        val session = active.get() ?: return
        synchronized(session) {
            if (session.accepting && session.hdrOutputs.add(fields)) event("hdr_output_observed", fields)
        }
    }

    fun isCapturedAudioEnabled(): Boolean = active.get()?.includeCapturedAudio == true
    private data class Session(
        val id: String,
        val directory: File,
        val startedWallMs: Long,
        val startedMonoNs: Long,
        val initialState: Map<String, String>,
        val includeCapturedAudio: Boolean,
        val queue: ArrayBlockingQueue<Item> = ArrayBlockingQueue(QUEUE_CAPACITY),
        val dropped: AtomicLong = AtomicLong(),
        val queuedBytes: AtomicLong = AtomicLong(),
        val acceptedLogBytes: AtomicLong = AtomicLong(),
        val lastAnalysisNs: AtomicLong = AtomicLong(),
        val gaps: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        val audioGaps: ConcurrentLinkedQueue<JSONObject> = ConcurrentLinkedQueue(),
        val audioGapCount: AtomicLong = AtomicLong(),
        val hdrOutputs: CopyOnWriteArraySet<Map<String, String>> = CopyOnWriteArraySet(),
        @Volatile var audioFailure: String? = null,
        @Volatile var accepting: Boolean = true,
        @Volatile var videoStarted: Boolean = false,
        @Volatile var videoStartNs: Long? = null,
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
            val channelMask: Int,
            val encoding: Int,
            val readResult: Int,
            val samples: ShortArray,
        ) : Item
        data class AudioSourceChanged(val monotonicNs: Long, val source: String) : Item
        data object Finish : Item
    }

    private fun enqueueAudioSourceChanged(session: Session, monotonicNs: Long, source: String) {
        synchronized(session) {
            if (!session.accepting) return
            if (!session.queue.offer(Item.AudioSourceChanged(monotonicNs, source))) {
                if (session.dropped.incrementAndGet() == 1L) {
                    session.gaps.add("bounded diagnostics queue overflowed")
                }
            }
        }
    }

    @Synchronized
    fun start(
        context: Context,
        initialState: Map<String, String>,
        includeCapturedAudio: Boolean = false,
    ): Boolean {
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
        val session = Session(
            id, directory, System.currentTimeMillis(), System.nanoTime(),
            initialState.toMap(), includeCapturedAudio,
        )
        active.set(session)
        statusFlow.value = DiagnosticsStatus(DiagnosticsState.PERMISSION_PENDING, message = "Waiting for screen-recording permission.")
        Thread({ writeSession(session) }, "lumen-diagnostics-writer").apply {
            isDaemon = true
            start()
        }
        event("session_started", mapOf(
            "sessionId" to id,
            "initialState" to JSONObject(initialState).toString(),
            "includeCapturedAudio" to includeCapturedAudio.toString(),
        ))
        val displayId = runCatching { context.display?.displayId }.getOrNull()
            ?: android.view.Display.DEFAULT_DISPLAY
        sampleDeviceTelemetry(context.applicationContext, session, displayId)
        return true
    }

    private fun sampleDeviceTelemetry(context: Context, session: Session, displayId: Int) {
        val displays = context.getSystemService(android.hardware.display.DisplayManager::class.java)
        val handler = Handler(Looper.getMainLooper())
        val audio = context.getSystemService(AudioManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        val battery = context.getSystemService(BatteryManager::class.java)
        val sampler = object : Runnable {
            override fun run() {
                if (active.get() !== session || !session.accepting) return
                runCatching {
                    val state = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    val fields = mutableMapOf<String, String>()
                    power?.let {
                        fields["thermalStatus"] = it.currentThermalStatus.toString()
                        fields["powerSaveMode"] = it.isPowerSaveMode.toString()
                    }
                    audio?.let {
                        fields["mediaVolumeIndex"] = it.getStreamVolume(AudioManager.STREAM_MUSIC).toString()
                        fields["mediaVolumeMax"] = it.getStreamMaxVolume(AudioManager.STREAM_MUSIC).toString()
                        fields["observedOutputDeviceTypes"] = it.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                            .joinToString(",") { device -> device.type.toString() }
                    }
                    if (state?.hasExtra(BatteryManager.EXTRA_TEMPERATURE) == true) {
                        fields["batteryTemperatureDeciC"] = state.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0).toString()
                    }
                    if (state?.hasExtra(BatteryManager.EXTRA_VOLTAGE) == true) {
                        fields["batteryVoltageMv"] = state.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0).toString()
                    }
                    battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                        ?.takeUnless { it == Int.MIN_VALUE }
                        ?.let { fields["batteryCurrentUa"] = it.toString() }
                    val screen = displays?.getDisplay(displayId)
                    fields["displayId"] = displayId.toString()
                    fields["hdrSdrRatio"] = if (Build.VERSION.SDK_INT >= 34 &&
                        screen != null && screen.isHdrSdrRatioAvailable
                    ) screen.hdrSdrRatio.toString() else "unavailable"
                    event("device_telemetry", fields)
                }.onFailure { event("device_telemetry_unavailable", mapOf("reason" to it.javaClass.simpleName)) }
                handler.postDelayed(this, 2_000)
            }
        }
        handler.post(sampler)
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

    private val mirroredEvents = setOf("app_resumed", "app_backgrounded", "permission_result", "media_projection_consent_result", "audio_source_requested", "audio_source_applied", "audio_read_error", "renderer_error", "file_playback_toggled", "hdr_glow_changed", "fft_size_applied", "display_mode_requested")

    fun event(name: String, fields: Map<String, String> = emptyMap()) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            LumenCapture.fromLocalEvent(name, fields)
        } else if (name in mirroredEvents) {
            LumenTelemetry.enqueue { LumenCapture.fromLocalEvent(name, fields) }
        }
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
        if (name == "audio_source_applied") {
            fields["source"]?.let { enqueueAudioSourceChanged(session, now, it) }
        }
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
        event("renderer_input_consumed", fields)
    }

    fun recordAudioRead(
        streamId: Long,
        source: String,
        sampleStartId: Long,
        sampleEndId: Long,
        sampleRate: Int,
        channelCount: Int,
        channelMask: Int,
        encoding: Int,
        readResult: Int,
        samples: ShortArray,
    ) {
        val session = active.get() ?: return
        val item = Item.AudioRead(
            System.nanoTime(), streamId, source, sampleStartId, sampleEndId, sampleRate,
            channelCount, channelMask, encoding, readResult, samples,
        )
        synchronized(session) {
            if (!session.accepting) {
                samples.fill(0.toShort())
                return
            }
            val queuedBytes = samples.size * 2L + 256L
            val queuedTotal = session.queuedBytes.addAndGet(queuedBytes)
            val logTotal = session.acceptedLogBytes.addAndGet(768L)
            val reason = when {
                logTotal > MAX_LOG_BYTES -> "diagnostics_log_limit"
                queuedTotal > MAX_QUEUED_BYTES -> "diagnostics_queue_memory_limit"
                !session.queue.offer(item) -> "diagnostics_queue_overflow"
                else -> null
            }
            if (reason != null) {
                session.queuedBytes.addAndGet(-queuedBytes)
                session.acceptedLogBytes.addAndGet(-768L)
                samples.fill(0.toShort())
                addAudioGap(session, JSONObject()
                    .put("monotonicTimeNs", item.monotonicNs)
                    .put("source", source)
                    .put("streamId", streamId)
                    .put("sampleStartId", sampleStartId)
                    .put("sampleEndId", sampleEndId)
                    .put("reason", reason))
                if (session.dropped.incrementAndGet() == 1L) {
                    session.gaps.add(
                        when (reason) {
                            "diagnostics_log_limit" -> "diagnostic log size limit reached (128 MiB)"
                            "diagnostics_queue_memory_limit" -> "diagnostics worker queue memory limit reached (16 MiB)"
                            else -> "bounded diagnostics queue overflowed"
                        },
                    )
                }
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

    fun videoStarted(width: Int, height: Int, frameRate: Int, bitrate: Int, startNs: Long) {
        val session = active.get() ?: return
        session.videoStartNs = startNs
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
            "recorderStartReturnedMonotonicNs" to startNs.toString(),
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
        statusFlow.value = DiagnosticsStatus(DiagnosticsState.SAVING, message = "Finishing audio and event logs…")
        PresetMetrics.current?.let { event("capture_end_metrics", it.snapshot()) }
        event("session_stopping")
        synchronized(session) { session.accepting = false }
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
        synchronized(session) {
            if (!session.accepting) return
            val bytes = text.toByteArray(Charsets.UTF_8).size.toLong()
            val queuedTotal = session.queuedBytes.addAndGet(bytes)
            val logTotal = session.acceptedLogBytes.addAndGet(bytes)
            val reason = when {
                logTotal > MAX_LOG_BYTES -> "diagnostics_log_limit"
                queuedTotal > MAX_QUEUED_BYTES -> "diagnostics_queue_memory_limit"
                !session.queue.offer(Item.Line(file, text)) -> "diagnostics_queue_overflow"
                else -> null
            }
            if (reason != null) {
                session.queuedBytes.addAndGet(-bytes)
                session.acceptedLogBytes.addAndGet(-bytes)
                if (session.dropped.incrementAndGet() == 1L) {
                    session.gaps.add(
                        when (reason) {
                            "diagnostics_log_limit" -> "diagnostic log size limit reached (128 MiB)"
                            "diagnostics_queue_memory_limit" -> "diagnostics worker queue memory limit reached (16 MiB)"
                            else -> "bounded diagnostics queue overflowed"
                        },
                    )
                }
            }
        }
    }

    private fun addAudioGap(session: Session, gap: JSONObject) {
        val total = session.audioGapCount.incrementAndGet()
        if (total <= MAX_AUDIO_GAP_RECORDS.toLong()) session.audioGaps.add(gap)
        if (total == 1L) session.gaps.add("captured audio sample/write gap occurred")
    }

    private fun writeSession(session: Session) {
        val writers = linkedMapOf<String, BufferedWriter>()
        var audioWriter: WavSegmentWriter? = null
        var audioSegmentIndex = 0
        var capturedAudioBytes = 0L
        try {
            writers["events.jsonl"] = writer(File(session.directory, "events.jsonl"))
            writers["audio-metrics.csv"] = writer(File(session.directory, "audio-metrics.csv")).also {
                it.appendLine("monotonic_ns,stream_id,source,sample_start_id,sample_end_id,sample_rate_hz,channels,left_rms,left_peak,right_rms,right_peak,correlation,clipped,silent,read_result_pcm_values")
            }
            writers["stereo-tone-metrics.csv"] = writer(File(session.directory, "stereo-tone-metrics.csv")).also {
                it.appendLine("monotonic_ns,stream_id,source,sample_start_id,sample_end_id,sample_rate_hz,left_400_hz_dbfs,left_800_hz_dbfs,right_400_hz_dbfs,right_800_hz_dbfs,left_leakage_db,right_leakage_db,left_isolation_db,right_isolation_db,channel_correlation,both_channels_active,flag_mono,flag_swapped,flag_insufficient_signal,expected_fixture_map")
            }
            writers["frame-timings.csv"] = writer(File(session.directory, "frame-timings.csv")).also {
                it.appendLine("monotonic_ns,analysis_frame_id,preset,renderer,render_start_ns,cpu_duration_ns,width_px,height_px,intensity,renderer_frame_count")
            }
            while (true) {
                val item = session.queue.take()
                when (item) {
                    is Item.Line -> session.queuedBytes.addAndGet(-item.text.toByteArray(Charsets.UTF_8).size.toLong())
                    is Item.AudioRead -> session.queuedBytes.addAndGet(-(item.samples.size * 2L + 256L))
                    else -> Unit
                }
                when (item) {
                    is Item.Line -> writers[item.file]?.appendLine(item.text)
                    is Item.AudioRead -> {
                        try {
                            writers["audio-metrics.csv"]?.appendLine(audioMetricsCsv(item))
                            writers["stereo-tone-metrics.csv"]?.appendLine(stereoToneMetricsCsv(item))
                            if (session.includeCapturedAudio && session.audioFailure == null) {
                                try {
                                    val previous = audioWriter
                                    if (previous != null && !previous.matches(item)) {
                                        if (previous.streamId == item.streamId &&
                                            previous.lastSampleId != item.sampleStartId
                                        ) {
                                            addAudioGap(session, JSONObject()
                                                .put("monotonicTimeNs", item.monotonicNs)
                                                .put("source", item.source)
                                                .put("streamId", item.streamId)
                                                .put("sampleStartId", previous.lastSampleId)
                                                .put("sampleEndId", item.sampleStartId)
                                                .put("reason", "sample_range_discontinuity"))
                                            session.gaps.add("captured audio sample range discontinuity")
                                        }
                                        previous.close("format_or_stream_changed", item.source, item.monotonicNs)
                                        writeAudioSegmentEvent(writers, previous)
                                        audioWriter = null
                                    }
                                    if (audioWriter == null) {
                                        audioSegmentIndex++
                                        val file = File(
                                            session.directory,
                                            "captured-audio/segment-%04d.wav".format(audioSegmentIndex),
                                        )
                                        audioWriter = WavSegmentWriter(file, audioSegmentIndex, item)
                                    }
                                    val bytes = item.samples.size * 2L
                                    val free = StatFs(session.directory.absolutePath).availableBytes
                                    if (capturedAudioBytes + bytes > MAX_CAPTURED_AUDIO_BYTES ||
                                        free < MIN_AUDIO_FREE_BYTES + bytes
                                    ) {
                                        audioWriter?.close("audio_recording_limit", item.source, item.monotonicNs)
                                        audioWriter?.let { writeAudioSegmentEvent(writers, it) }
                                        audioWriter = null
                                        session.audioFailure = if (capturedAudioBytes + bytes > MAX_CAPTURED_AUDIO_BYTES) {
                                            "captured audio reached the 256 MiB WAV limit"
                                        } else {
                                            "captured audio stopped because free storage fell below 16 MiB"
                                        }
                                        addAudioGap(session, JSONObject()
                                            .put("monotonicTimeNs", item.monotonicNs)
                                            .put("source", item.source)
                                            .put("streamId", item.streamId)
                                            .put("sampleStartId", item.sampleStartId)
                                            .put("sampleEndId", item.sampleEndId)
                                            .put("reason", session.audioFailure))
                                        session.gaps.add("captured audio: ${session.audioFailure}")
                                    } else {
                                        audioWriter?.append(item)
                                        capturedAudioBytes += bytes
                                    }
                                } catch (e: Exception) {
                                    runCatching { audioWriter?.close("audio_write_failed", item.source, item.monotonicNs) }
                                    audioWriter?.let { runCatching { writeAudioSegmentEvent(writers, it) } }
                                    audioWriter = null
                                    session.audioFailure = "captured audio write failed: ${e.message ?: e.javaClass.simpleName}"
                                    addAudioGap(session, JSONObject()
                                        .put("monotonicTimeNs", item.monotonicNs)
                                        .put("source", item.source)
                                        .put("streamId", item.streamId)
                                        .put("sampleStartId", item.sampleStartId)
                                        .put("sampleEndId", item.sampleEndId)
                                        .put("reason", session.audioFailure))
                                    session.gaps.add("captured audio: ${session.audioFailure}")
                                }
                            }
                        } finally {
                            item.samples.fill(0.toShort())
                        }
                    }
                    is Item.AudioSourceChanged -> {
                        val segment = audioWriter
                        if (segment != null && segment.source != item.source) {
                            segment.close("source_changed", item.source, item.monotonicNs)
                            writeAudioSegmentEvent(writers, segment)
                            audioWriter = null
                        }
                    }
                    Item.Finish -> break
                }
            }
            audioWriter?.close()
            audioWriter?.let { writeAudioSegmentEvent(writers, it) }
            session.audioFailure?.let { failure ->
                writers["events.jsonl"]?.appendLine(JSONObject()
                    .put("schemaVersion", SCHEMA_VERSION)
                    .put("type", "captured_audio_stopped")
                    .put("reason", failure)
                    .put("clockDomain", "System.nanoTime")
                    .put("monotonicTimeNs", System.nanoTime())
                    .toString())
            }
            session.audioGaps.forEach { gap ->
                val event = JSONObject()
                    .put("schemaVersion", SCHEMA_VERSION)
                    .put("type", "audio_capture_gap")
                    .put("clockDomain", "System.nanoTime")
                gap.keys().forEach { key -> event.put(key, gap.get(key)) }
                writers["events.jsonl"]?.appendLine(event.toString())
            }
            if (session.audioGapCount.get() > session.audioGaps.size.toLong()) {
                writers["events.jsonl"]?.appendLine(JSONObject()
                    .put("schemaVersion", SCHEMA_VERSION)
                    .put("type", "audio_gap_records_truncated")
                    .put("totalGapCount", session.audioGapCount.get())
                    .put("recordedGapDetails", session.audioGaps.size)
                    .put("clockDomain", "System.nanoTime")
                    .toString())
            }
            writers.values.forEach(BufferedWriter::close)
            val statusReason = session.videoFailure ?: if (session.videoStarted) null else "Screen video unavailable."
            val captureComplete = session.videoStarted && statusReason == null &&
                session.dropped.get() == 0L && session.gaps.isEmpty()
            statusFlow.value = DiagnosticsStatus(DiagnosticsState.SAVING, message = "Analyzing screen frames…")
            val visualEvidence = VisualEvidence.analyzeForExport(
                session.directory, session.videoStartNs, session.initialState["preset"] ?: "unknown",
            ) { processed, total ->
                val current = statusFlow.value
                if (current.state == DiagnosticsState.SAVING && current.message?.startsWith("Analyzing") == true) {
                    statusFlow.compareAndSet(current, current.copy(message = "Analyzing screen frames: $processed / $total"))
                }
            }
            statusFlow.value = DiagnosticsStatus(DiagnosticsState.SAVING, message = "Checking session files…")
            val summary = JSONObject()
                .put("schemaVersion", SCHEMA_VERSION)
                .put("sessionId", session.id)
                .put("status", "partial")
                .put("captureStatus", if (captureComplete) "complete" else "partial")
                .put("startedEpochMs", session.startedWallMs)
                .put("stoppedEpochMs", System.currentTimeMillis())
                .put("observedPresetFrameMetrics", frameSummary(File(session.directory, "frame-timings.csv"), session.videoStarted))
                .put("videoEnabled", session.videoStarted)
                .put("capturedAudioRequested", session.includeCapturedAudio)
                .put("capturedAudioBytes", capturedAudioBytes)
                .put("capturedAudioByteLimit", MAX_CAPTURED_AUDIO_BYTES)
                .put("capturedAudioFailure", session.audioFailure ?: JSONObject.NULL)
                .put("capturedAudioSegmentCount", audioSegmentIndex)
                .put("capturedAudioGapCount", session.audioGapCount.get())
                .put("capturedAudioGapDetailsWritten", session.audioGaps.size)
                .put("visualEvidence", visualEvidence)
                .put("hdrOutput", JSONObject()
                    .put("requestedAtStart", session.initialState["hdrRequested"]?.toBooleanStrictOrNull() ?: JSONObject.NULL)
                    .put("observations", JSONArray(session.hdrOutputs.map { JSONObject(it) }))
                    .put("displayHeadroomSource", "device_telemetry.hdrSdrRatio")
                    .put("frameBrightnessSource", "frame-brightness.csv: normalized mean and peak decoded luma")
                    .put("displayPresentationVerified", false))
                .put("videoMissingReason", statusReason ?: JSONObject.NULL)
                .put("droppedQueuedRecords", session.dropped.get())
                .put("gaps", JSONArray(session.gaps))
                .put("capabilities", JSONArray(listOf(
                    "monotonic_event_timestamps",
                    "capture_read_channel_metrics_when_audio_record_is_active",
                    "opt_in_captured_audio_wav_when_audio_record_is_active",
                    "pre_downmix_per_channel_400_800_hz_measurements",
                    "analysis_frame_to_renderer_frame_join_ids",
                    "MediaProjection_screen_video_when_permission_granted",
                    "captured_pixel_region_metrics_and_transition_stills_when_video_decodes",
                )))
                .put("unavailableEvidence", JSONArray(listOf(
                    "GPU execution duration and hardware presentation timestamps are not exposed by this build.",
                    "First encoded-frame arrival and calibrated audio/video alignment are not measured.",
                    "AudioPlaybackCapture/Visualizer-derived FILE and INTERNAL metrics are not equivalent to raw route loopback.",
                    if (session.includeCapturedAudio && audioSegmentIndex == 0) {
                        "Captured audio was requested but no AudioRecord PCM was available for WAV export."
                    } else "FILE and DEMO sources do not expose AudioRecord PCM for WAV export.",
                    "Renderer consumption is observed at the implemented application/native call sites only.",
                    "Stereo tone metrics require an active 400 Hz left / 800 Hz right fixture; no on-device fixture run is claimed.",
                    "Battery current is device-wide. Active playback-route volume and app-specific power are not measured.",
                    "Clock calibration uncertainty has not been empirically measured.",
                )))
            File(session.directory, "summary.json").writeText(summary.toString(2))
            File(session.directory, "summary.txt").writeText(
                "Lumen diagnostics session ${session.id}\n" +
                    "Capture complete: $captureComplete\n" +
                    "Video: ${if (session.videoStarted) "recorded" else "unavailable"}\n" +
                    "Captured audio WAV requested: ${session.includeCapturedAudio}\n" +
                    "Captured audio segments: $audioSegmentIndex; audio gap count: ${session.audioGapCount.get()}\n" +
                    "Stereo tone windows: see stereo-tone-metrics.csv\n" +
                    "Dropped queued records: ${session.dropped.get()}\n" +
                    "Decoded samples: ${visualEvidence.optInt("decodedFrames")}\n" +
                    "Preset switches logged: ${visualEvidence.optInt("presetSwitchEvents")}\n" +
                    "Transition screenshots: ${visualEvidence.optInt("transitionScreenshots")}\n" +
                    "Audio/visible correlations: ${visualEvidence.optInt("correlationsComputed")}\n" +
                    "HDR render paths: ${session.hdrOutputs.joinToString { "${it["preset"]}=${it["format"]}" }.ifEmpty { "unobserved" }}\n" +
                    "HDR display presentation: unverified\n" +
                    "Evidence coverage and limitations are listed in summary.json.\n",
            )
            writeManifest(session, statusReason, capturedAudioBytes, audioSegmentIndex)
            val archive = File(session.directory.parentFile, "${session.id}.7z")
            val temporaryArchive = File(session.directory.parentFile, "${session.id}.7z.tmp")
            val estimatedBytes = session.directory.walkTopDown().filter(File::isFile).sumOf { it.length() }
            val availableBytes = StatFs(session.directory.parentFile!!.absolutePath).availableBytes
            if (availableBytes < estimatedBytes + 8L * 1024 * 1024) {
                throw java.io.IOException("Not enough free storage to package the session; source files were retained.")
            }
            val lzma2 = SevenZMethodConfiguration(
                SevenZMethod.LZMA2, LZMA2Options(7).apply { dictSize = 8 * 1024 * 1024 },
            )
            val copy = SevenZMethodConfiguration(SevenZMethod.COPY)
            val storedExtensions = setOf("mp4", "jpg")
            val buffer = ByteArray(64 * 1024)
            var archivedBytes = 0L
            var reportedPercent = 0
            statusFlow.value = DiagnosticsStatus(DiagnosticsState.SAVING, message = "Compressing session archive: 0%")
            SevenZOutputFile(temporaryArchive).use { output ->
                session.directory.walkTopDown().filter(File::isFile).forEach { file ->
                    val name = file.relativeTo(session.directory).invariantSeparatorsPath
                    val entry = output.createArchiveEntry(file, name)
                    entry.setContentMethods(listOf(if (file.extension in storedExtensions) copy else lzma2))
                    output.putArchiveEntry(entry)
                    file.inputStream().buffered().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            archivedBytes += read
                            val percent = (100 * archivedBytes / estimatedBytes.coerceAtLeast(1)).toInt().coerceAtMost(99)
                            if (percent > reportedPercent) {
                                reportedPercent = percent
                                statusFlow.value = DiagnosticsStatus(DiagnosticsState.SAVING, message = "Compressing session archive: $percent%")
                            }
                        }
                    }
                    output.closeArchiveEntry()
                }
            }
            statusFlow.value = DiagnosticsStatus(DiagnosticsState.SAVING, message = "Finishing the archive…")
            if (!temporaryArchive.renameTo(archive)) {
                temporaryArchive.delete()
                throw java.io.IOException("Could not finalize the session 7z archive; source files were retained.")
            }
            statusFlow.value = DiagnosticsStatus(
                DiagnosticsState.SAVED,
                export = archive,
                message = if (captureComplete && !visualEvidence.has("reason") && !visualEvidence.optBoolean("analysisTimeLimitReached")) {
                    "Session 7z archive saved."
                } else
                    "Session saved with partial or missing evidence; see summary.json.",
            )
            active.compareAndSet(session, null)
        } catch (e: Exception) {
            runCatching { audioWriter?.close() }
            writers.values.forEach { runCatching { it.close() } }
            session.queue.forEach { item ->
                if (item is Item.AudioRead) item.samples.fill(0.toShort())
            }
            session.queue.clear()
            session.queue.offer(Item.Finish)
            File(session.directory.parentFile, "${session.id}.7z.tmp").delete()
            fail(session, "Could not finalize diagnostics ZIP: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun writeManifest(
        session: Session,
        videoReason: String?,
        capturedAudioBytes: Long,
        audioSegmentCount: Int,
    ) {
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
            .put("capturedAudioRequested", session.includeCapturedAudio)
            .put("capturedAudioFailure", session.audioFailure ?: JSONObject.NULL)
            .put("capturedAudioBytes", capturedAudioBytes)
            .put("capturedAudioByteLimit", MAX_CAPTURED_AUDIO_BYTES)
            .put("capturedAudioSegmentCount", audioSegmentCount)
            .put("capturedAudioGapCount", session.audioGapCount.get())
            .put("capturedAudioGapDetailsWritten", session.audioGaps.size)
            .put("limits", JSONObject()
                .put("diagnosticsLogBytes", MAX_LOG_BYTES)
                .put("capturedAudioBytes", MAX_CAPTURED_AUDIO_BYTES)
                .put("videoBytes", 512L * 1024 * 1024)
                .put("queueRecords", QUEUE_CAPACITY))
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
        return row
    }

    private fun stereoToneMetricsCsv(item: Item.AudioRead): String {
        val channels = item.channels.coerceAtLeast(1)
        val frames = item.samples.size / channels
        val left400 = toneDbfs(item.samples, frames, channels, 0, item.sampleRate, 400.0)
        val left800 = toneDbfs(item.samples, frames, channels, 0, item.sampleRate, 800.0)
        val right400 = if (channels > 1) toneDbfs(item.samples, frames, channels, 1, item.sampleRate, 400.0) else null
        val right800 = if (channels > 1) toneDbfs(item.samples, frames, channels, 1, item.sampleRate, 800.0) else null
        val correlation = channelCorrelation(item.samples, frames, channels)
        val leftRms = channelRmsDbfs(item.samples, frames, channels, 0)
        val rightRms = if (channels > 1) channelRmsDbfs(item.samples, frames, channels, 1) else null
        val mono = channels < 2 || (
            correlation != null && correlation > 0.995f &&
                right400 != null && right800 != null &&
                kotlin.math.abs(left400 - right400) < 2f &&
                kotlin.math.abs(left800 - right800) < 2f
            )
        val leftTonePeak = maxOf(left400, left800)
        val rightTonePeak = maxOf(right400 ?: -120f, right800 ?: -120f)
        val insufficient = channels < 2 || leftRms < -60f || rightRms == null || rightRms < -60f ||
            leftTonePeak < -60f || rightTonePeak < -60f
        val swapped = channels > 1 &&
            left800 > left400 + 6f && right400 != null && right800 != null &&
            right400 > right800 + 6f
        val leftLeakage = left800 - left400
        val rightLeakage = if (right400 != null && right800 != null) right400 - right800 else null
        val leftIsolation = left400 - left800
        val rightIsolation = if (rightLeakage != null) -rightLeakage else null
        return listOf(
            item.monotonicNs, item.streamId, item.source, item.sampleStartId, item.sampleEndId,
            item.sampleRate, left400, left800, right400 ?: "", right800 ?: "",
            leftLeakage, rightLeakage ?: "", leftIsolation, rightIsolation ?: "",
            correlation ?: "",
            channels > 1 && leftRms > -60f && rightRms != null && rightRms > -60f,
            mono, swapped, insufficient, "left_400Hz_right_800Hz",
        ).joinToString(",") { csvField(it.toString()) }
    }

    private fun toneDbfs(
        samples: ShortArray,
        frames: Int,
        channels: Int,
        channel: Int,
        sampleRate: Int,
        frequency: Double,
    ): Float {
        if (frames < 2 || sampleRate <= 0 || channel >= channels) return -120f
        var real = 0.0
        var imaginary = 0.0
        var windowSum = 0.0
        for (index in 0 until frames) {
            val window = 0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * index / (frames - 1))
            val sample = samples[index * channels + channel] / 32768.0
            val phase = 2.0 * Math.PI * frequency * index / sampleRate
            real += sample * window * kotlin.math.cos(phase)
            imaginary -= sample * window * kotlin.math.sin(phase)
            windowSum += window
        }
        val peak = 2.0 * kotlin.math.sqrt(real * real + imaginary * imaginary) / windowSum
        val rms = peak / kotlin.math.sqrt(2.0)
        return if (rms > 0.0) (20.0 * kotlin.math.log10(rms)).toFloat().coerceAtLeast(-120f) else -120f
    }

    private fun channelRmsDbfs(samples: ShortArray, frames: Int, channels: Int, channel: Int): Float {
        if (frames < 1 || channel >= channels) return -120f
        var squareSum = 0.0
        for (index in 0 until frames) {
            val sample = samples[index * channels + channel] / 32768.0
            squareSum += sample * sample
        }
        val rms = kotlin.math.sqrt(squareSum / frames)
        return if (rms > 0.0) (20.0 * kotlin.math.log10(rms)).toFloat().coerceAtLeast(-120f) else -120f
    }

    private fun channelCorrelation(samples: ShortArray, frames: Int, channels: Int): Float? {
        if (channels < 2 || frames < 2) return null
        var left = 0.0
        var right = 0.0
        var leftSquare = 0.0
        var rightSquare = 0.0
        var cross = 0.0
        for (index in 0 until frames) {
            val l = samples[index * channels] / 32768.0
            val r = samples[index * channels + 1] / 32768.0
            left += l
            right += r
            leftSquare += l * l
            rightSquare += r * r
            cross += l * r
        }
        val divisor = frames.toDouble()
        val leftMean = left / divisor
        val rightMean = right / divisor
        val leftVariance = (leftSquare / divisor - leftMean * leftMean).coerceAtLeast(0.0)
        val rightVariance = (rightSquare / divisor - rightMean * rightMean).coerceAtLeast(0.0)
        if (leftVariance == 0.0 || rightVariance == 0.0) return null
        return ((cross / divisor - leftMean * rightMean) /
            kotlin.math.sqrt(leftVariance * rightVariance)).toFloat()
    }

    private class WavSegmentWriter(
        private val file: File,
        val index: Int,
        first: Item.AudioRead,
    ) {
        private val output = java.io.RandomAccessFile(file.also { it.parentFile?.mkdirs() }, "rw")
        val source = first.source
        val streamId = first.streamId
        val sampleRate = first.sampleRate
        val channels = first.channels.coerceAtLeast(1)
        val channelMask = first.channelMask
        val encoding = first.encoding
        val firstSampleId = first.sampleStartId
        var lastSampleId = first.sampleStartId
            private set
        private var startNs = first.monotonicNs
        private var endNs = first.monotonicNs
        private var dataBytes = 0L
        private var closed = false
        var closeReason = "session_stopped"
            private set
        var nextSource: String? = null
            private set
        val dataByteCount: Long get() = dataBytes
        val startMonotonicNs: Long get() = startNs
        val endMonotonicNs: Long get() = endNs

        init {
            output.setLength(0)
            output.write(ByteArray(44))
        }

        fun matches(item: Item.AudioRead): Boolean =
            source == item.source && streamId == item.streamId &&
                sampleRate == item.sampleRate && channels == item.channels &&
                channelMask == item.channelMask && encoding == item.encoding &&
                lastSampleId == item.sampleStartId

        fun append(item: Item.AudioRead) {
            check(!closed) { "WAV segment is closed" }
            require(encoding == AudioFormat.ENCODING_PCM_16BIT) { "WAV export supports PCM16 only" }
            val bytes = ByteArray(item.samples.size * 2)
            for (index in item.samples.indices) {
                val value = item.samples[index].toInt()
                bytes[index * 2] = value.toByte()
                bytes[index * 2 + 1] = (value shr 8).toByte()
            }
            output.write(bytes)
            bytes.fill(0)
            dataBytes += item.samples.size * 2L
            lastSampleId = item.sampleEndId
            endNs = item.monotonicNs
        }

        fun close(reason: String = "session_stopped", followingSource: String? = null, endTimeNs: Long? = null) {
            if (closed) return
            closed = true
            closeReason = reason
            nextSource = followingSource
            if (endTimeNs != null) endNs = maxOf(endNs, endTimeNs)
            output.seek(0)
            writeAscii("RIFF")
            writeIntLe((36L + dataBytes).toInt())
            writeAscii("WAVE")
            writeAscii("fmt ")
            writeIntLe(16)
            writeShortLe(1)
            writeShortLe(channels)
            writeIntLe(sampleRate)
            writeIntLe(sampleRate * channels * 2)
            writeShortLe(channels * 2)
            writeShortLe(16)
            writeAscii("data")
            writeIntLe(dataBytes.toInt())
            output.fd.sync()
            output.close()
        }

        private fun writeAscii(text: String) = output.write(text.toByteArray(Charsets.US_ASCII))

        private fun writeShortLe(value: Int) {
            output.write(value and 0xff)
            output.write((value shr 8) and 0xff)
        }

        private fun writeIntLe(value: Int) {
            output.write(value and 0xff)
            output.write((value shr 8) and 0xff)
            output.write((value shr 16) and 0xff)
            output.write((value shr 24) and 0xff)
        }
    }

    private fun writeAudioSegmentEvent(writers: Map<String, BufferedWriter>, segment: WavSegmentWriter) {
        writers["events.jsonl"]?.appendLine(JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("type", "captured_audio_segment")
            .put("file", "captured-audio/segment-%04d.wav".format(segment.index))
            .put("source", segment.source)
            .put("streamId", segment.streamId)
            .put("sampleRateHz", segment.sampleRate)
            .put("channelCount", segment.channels)
            .put("channelMask", segment.channelMask)
            .put("encoding", segment.encoding)
            .put("pcmFormat", "PCM_16BIT_LE")
            .put("channelOrder", "AudioRecord interleaved channel order")
            .put("processing", "captured before downmix, gain, or FFT")
            .put("startMonotonicNs", segment.startMonotonicNs)
            .put("endMonotonicNs", segment.endMonotonicNs)
            .put("sampleStartId", segment.firstSampleId)
            .put("sampleEndId", segment.lastSampleId)
            .put("sampleTimestampMeasurement", "AudioRecord.read return; first-sample time not directly exposed")
            .put("dataBytes", segment.dataByteCount)
            .put("segmentCloseReason", segment.closeReason)
            .put("nextSource", segment.nextSource ?: JSONObject.NULL)
            .toString())
    }

    private fun csvField(value: String): String {
        val normalized = value.replace('\r', ' ').replace('\n', ' ')
        return if (normalized.any { it == ',' || it == '"' }) {
            "\"${normalized.replace("\"", "\"\"")}\""
        } else normalized
    }

    internal fun parseCsvLine(line: String): List<String> {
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
