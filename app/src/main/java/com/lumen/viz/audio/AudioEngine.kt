package com.lumen.viz.audio

import com.lumen.viz.diagnostics.LumenTelemetry
import com.lumen.viz.diagnostics.LumenCapture
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaPlayer
import android.media.audiofx.Visualizer
import android.media.projection.MediaProjection
import android.net.Uri
import android.util.Log
import com.lumen.viz.BuildConfig
import com.lumen.viz.diagnostics.DiagnosticsSession
import com.lumen.viz.model.AudioSource
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class MilkdropAudio(
    val left: FloatArray,
    val right: FloatArray?,
    val sampleRate: Float,
    val analysisFrameId: Long = 0,
    val sourceName: String = "unavailable",
    val sampleStartId: Long = 0,
    val sampleEndId: Long = 0,
    val requestedFftSize: Int = 0,
    val effectiveFftSize: Int = 0,
    val sensitivity: Float = 1f,
    val intensity: Float = 0f,
    val channelMask: Int = 0,
    val encoding: String = "unavailable",
    val implementation: String = "unavailable",
    val fallback: String = "none",
    val pcmRawOrProcessed: String = "unavailable",
    val sampleCapturedAtNs: Long = 0L,
)

data class FilePlaybackSample(
    val positionMs: Int,
    val capturedAtNanos: Long,
    val requestedFftSize: Int,
    val sensitivity: Float,
)

data class StereoVisualFeatures(
    val left: FloatArray,
    val right: FloatArray,
)

data class Frame(
    val bars: FloatArray,
    val wave: FloatArray,
    val rightWave: FloatArray? = null,
    val effectiveFftSize: Int? = null,
    val milkdropAudio: MilkdropAudio? = null,
    val spectrum: FloatArray = FloatArray(0),
    val filePlaybackSample: FilePlaybackSample? = null,
    val frameId: Long = 0,
    val sourceName: String = "unavailable",
    val sampleStartId: Long = 0,
    val sampleEndId: Long = 0,
    val sampleRateHz: Int = 0,
    val requestedFftSize: Int = 0,
    val sensitivity: Float = 1f,
    val sampleCapturedAtNs: Long = 0,
    val inputChannelCount: Int = 0,
    val inputChannelMask: Int = 0,
    val inputEncoding: String = "unavailable",
    val inputImplementation: String = "unavailable",
    val inputFallback: String = "none",
    val pcmRawOrProcessed: String = "unavailable",
    val stereoVisualFeatures: StereoVisualFeatures? = null,
) {
    // The strongest smoothed band drives whole-frame motion in Pulse and Wave.
    val intensity: Float = bars.maxOrNull()?.coerceIn(0f, 1f) ?: 0f
}

class AudioEngine(private val context: Context) {

    companion object {
        private const val CAPTURE_SIGNAL_THRESHOLD = 40f / 32768f
        const val MAX_FFT = 2048
        const val BARS = 48
        const val WAVE = 256
        val FFT_OPTIONS = intArrayOf(512, 1024, 2048)
        private const val INTERNAL_RATE = 48_000
        private const val TAG = "Lumen"
    }

    @Volatile var fftSize = 1024
        private set

    private val lock = Any()
    private val latestLeft = FloatArray(MAX_FFT)
    private val latestRight = FloatArray(MAX_FFT)
    private var latestSampleCount = 0
    private var pcmSink: com.lumen.viz.ui.VulkanAudioSink? = null
    private val fileClock = SnapshotClock()
    private var monoScratch = FloatArray(0)

    fun setVulkanSink(sink: com.lumen.viz.ui.VulkanAudioSink?) = synchronized(lock) {
        pcmSink?.clear()
        fileClock.reset()
        pcmSink = sink
        sink?.requestReset()
    }

    // Called under the capture lock. Only the newly appended tail is fresh.
    private fun publishFresh(start: Int, count: Int, rate: Int) {
        val sink = pcmSink ?: return
        if (monoScratch.size < count) monoScratch = FloatArray(count)
        for (i in 0 until count) {
            monoScratch[i] = (latestLeft[start + i] + latestRight[start + i]) * 0.5f
        }
        sink.submitPcm(monoScratch, 0, count, rate)
    }

    private var latestSampleStartId = 0L
    private var latestSampleEndId = 0L
    private var latestSampleCaptureNs = 0L
    private val sampleCounter = AtomicLong()
    private val visualizerSampleCounter = AtomicLong()
    private val analysisCounter = AtomicLong()
    private val streamCounter = AtomicLong()
    private val audioFeatures = AudioFeatureAnalyzer()
    private val leftFeatures = AudioFeatureAnalyzer()
    private val rightFeatures = AudioFeatureAnalyzer()
    private var stereoAnalysisMode = StereoAnalysis.NONE
    private var lastInternalFrameDiagMs = 0L
    private var lastFallbackDiagMs = 0L
    private var lastFileFrameDiagNs = 0L
    private var lastFrameMs: Long? = null
    private var elapsedMs = 1000f / 90f
    @Volatile private var running = false
    @Volatile private var source = AudioSource.DEMO
    @Volatile private var idle = false

    private var record: AudioRecord? = null
    @Volatile private var micSampleRate = 48_000
    @Volatile private var micReader: Thread? = null
    @Volatile private var captureChannelCount = 0
    @Volatile private var captureChannelMask = 0
    @Volatile private var captureEncoding = "unavailable"
    @Volatile private var thread: Thread? = null
    private var player: MediaPlayer? = null
    private var viz: Visualizer? = null
    private val fileWave = ByteArray(MAX_FFT)

    /** Silent state: no audio flowing, so bars sit at zero. */
    fun goIdle() {
        stop()
        idle = true
    }

    /** Returns null on success, or an error message for the UI. */
    @Volatile private var pendingSource: AudioSource? = null

    fun start(src: AudioSource, fileUri: Uri? = null): String? {
        val err = startSource(src, fileUri)
        pendingSource = if (err == null) src else null
        LumenCapture.event("audio_start", mapOf(
            "source" to src.name, "status" to if (err == null) "started" else "failed"
        ), failure = err != null)
        idle = err != null
        return err
    }

    private fun startSource(src: AudioSource, fileUri: Uri?): String? {
        stop()
        source = src
        audioFeatures.reset()
        leftFeatures.reset()
        rightFeatures.reset()
        lastFrameMs = null
        return try {
            when (src) {
                AudioSource.DEMO -> null
                AudioSource.MIC -> { startMic(); null }
                AudioSource.INTERNAL -> {
                    val proj: MediaProjection = ProjectionService.projection
                        ?: run {
                            CaptureDiagnostics.warn(TAG, "Internal audio requested without an active projection")
                            return "Screen capture not granted"
                        }
                    startRecord(buildInternal(proj))
                    null
                }
                AudioSource.FILE -> {
                    val uri = fileUri ?: return "No file picked"
                    startFile(uri)
                    null
                }
            }
        } catch (e: Exception) {
            if (src == AudioSource.INTERNAL) {
                CaptureDiagnostics.error(TAG, "Starting internal audio failed", e)
            } else {
                Log.e(TAG, "start $src failed", e)
            }
            stop()
            "Could not start $src: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun stop() {
        running = false
        val previousMicReader = micReader
        micReader = null
        previousMicReader?.interrupt()
        if (previousMicReader != null && previousMicReader !== Thread.currentThread()) {
            try { previousMicReader.join(250) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        try { record?.stop() } catch (_: Exception) {}
        record?.release()
        record = null
        thread = null
        try { viz?.setEnabled(false) } catch (_: Exception) {}
        viz?.release()
        viz = null
        player?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        player = null
        synchronized(lock) {
            latestLeft.fill(0f)
            latestRight.fill(0f)
            latestSampleCount = 0
            fileClock.reset()
            pcmSink?.requestReset()
            latestSampleStartId = sampleCounter.get()
            latestSampleEndId = latestSampleStartId
            latestSampleCaptureNs = 0L
        }
    }

    /** Applies immediately to mic/internal, and rebuilds the file visualizer if one is playing. */
    fun setFftSize(n: Int) {
        require(n in FFT_OPTIONS) { "Unsupported FFT size: $n" }
        if (n == fftSize) return
        synchronized(lock) {
            latestSampleCount = 0
            fftSize = n
        }
        if (source == AudioSource.FILE && player != null) rebuildVisualizer()
    }

    // ---- file playback controls (used by the transport bar) -----------------

    fun isLive(): Boolean = record != null || player != null || (running && micReader?.isAlive == true)

    fun isPlaying(): Boolean = try { player?.isPlaying == true } catch (_: Exception) { false }

    fun togglePlay() {
        val p = player ?: return
        try {
            if (p.isPlaying) {
                p.pause()
                resetFileAudio()
            } else {
                if (p.duration > 0 && p.currentPosition >= p.duration - 50) p.seekTo(0)
                p.start()
            }
        } catch (_: Exception) {}
    }

    private fun resetFileAudio() = synchronized(lock) {
        fileClock.reset()
        pcmSink?.requestReset()
        audioFeatures.reset()
    }

    fun seekRatio(r: Float) {
        val p = player ?: return
        resetFileAudio()
        try { p.seekTo((r.coerceIn(0f, 1f) * p.duration).toInt()) } catch (_: Exception) {}
    }

    /** Returns (positionMs, durationMs). */
    fun position(): Pair<Int, Int> {
        val p = player ?: return 0 to 0
        return try { p.currentPosition to p.duration.coerceAtLeast(0) } catch (_: Exception) { 0 to 0 }
    }

    // ---- per-frame output ---------------------------------------------------

    enum class StereoAnalysis { NONE, BANDS }

    // Aggregate on the analysis thread, independent of optional screen recording.
    private var windowStart = 0L
    private var lastTick = 0L
    private var ticks = 0
    private var slowTicks = 0
    private var peak = 0f
    private var observedSource = AudioSource.DEMO

    private fun reportHealth(frame: Frame, now: Long, gain: Float) {
        val input = source
        if (input != observedSource || now - lastTick > 1000 || now <= lastTick) {
            observedSource = input
            windowStart = now
            ticks = 0
            slowTicks = 0
            peak = 0f
        } else if (now - lastTick > 50) slowTicks++
        lastTick = now
        if (idle || input == AudioSource.DEMO) {
            windowStart = now
            ticks = 0
            slowTicks = 0
            peak = 0f
            return
        }
        ticks++
        peak = maxOf(peak, frame.intensity)
        val elapsed = now - windowStart
        if (elapsed < 5000) return
        val captured = if (input == AudioSource.FILE) frame.sampleCapturedAtNs
            else synchronized(lock) { latestSampleCaptureNs }
        val age = if (captured > 0) (System.nanoTime() - captured) / 1_000_000 else -1L
        val state = when {
            input == AudioSource.FILE && !isPlaying() -> "paused"
            captured == 0L -> "no_samples"
            age > 500 -> "stale_samples"
            peak < .01f -> "low_signal"
            else -> "active"
        }
        val slowCount = slowTicks
        val tickCount = ticks
        val peakValue = peak
        val rate = frame.sampleRateHz
        val fft = frame.effectiveFftSize ?: 0
        LumenTelemetry.enqueue {
            LumenCapture.event("audio_analysis_health", mapOf(
                "source" to input.name, "status" to state,
                "sample_age_ms" to age.toString(), "sample_rate" to rate.toString(),
                "fft_size" to fft.toString(),
                "analysis_hz" to (tickCount * 1000L / elapsed).toString(),
                "slow_ticks_50ms" to slowCount.toString(), "peak_pct" to (peakValue * 100).toInt().toString(),
                "gain_x100" to (gain * 100).toInt().toString()
            ), warning = state == "no_samples" || state == "stale_samples" || slowCount > 5)
        }
        windowStart = now
        ticks = 0
        slowTicks = 0
        peak = 0f
    }

    fun frame(
        nowMs: Long, sens: Float, milkdrop: Boolean = false,
        stereoAnalysis: StereoAnalysis = StereoAnalysis.NONE,
    ): Frame {
        if (stereoAnalysisMode != stereoAnalysis) {
            leftFeatures.reset()
            rightFeatures.reset()
            stereoAnalysisMode = stereoAnalysis
        }
        elapsedMs = lastFrameMs?.let { (nowMs - it).coerceAtLeast(0L).toFloat() } ?: (1000f / 90f)
        lastFrameMs = nowMs
        val sourceFrame = if (idle) Frame(FloatArray(BARS), FloatArray(WAVE) { 0.5f })
        else render(nowMs, sens, milkdrop)
        if (!idle && pendingSource == source && (source == AudioSource.DEMO || sourceFrame.sampleRateHz > 0)) {
            val selected = source
            pendingSource = null
            val channels = when (selected) {
                AudioSource.FILE -> 1
                AudioSource.DEMO -> 0
                else -> captureChannelCount
            }
            val rate = sourceFrame.sampleRateHz
            val fft = sourceFrame.effectiveFftSize ?: 0
            LumenTelemetry.enqueue { LumenTelemetry.onAudioSourceChanged(selected.name, rate, channels, fft) }
        }
        reportHealth(sourceFrame, nowMs, sens)
        // The capture thread can advance during FFT analysis. Use the IDs
        // copied with this PCM window, even when diagnostics are disabled.
        val audio = sourceFrame.milkdropAudio
        if (!DiagnosticsSession.isActive()) {
            if (audio == null) return sourceFrame
            return sourceFrame.copy(milkdropAudio = audio.copy(
                sensitivity = sens, intensity = sourceFrame.intensity,
                sourceName = source.name,
                sampleStartId = maxOf(sourceFrame.sampleStartId, sourceFrame.sampleEndId - audio.left.size),
                sampleEndId = sourceFrame.sampleEndId,
                sampleCapturedAtNs = sourceFrame.sampleCapturedAtNs,
            ))
        }
        val sampleRange = Triple(sourceFrame.sampleStartId, sourceFrame.sampleEndId, sourceFrame.sampleCapturedAtNs)
        val inputImplementation = when {
            idle -> "silence_substitution"
            source == AudioSource.MIC || source == AudioSource.INTERNAL ->
                if (source == AudioSource.MIC) "Microphone_Oboe" else "AudioPlaybackCapture_AudioRecord"
            source == AudioSource.FILE -> "android.media.audiofx.Visualizer_waveform"
            else -> "synthetic_demo"
        }
        val inputChannels = if (idle) 0 else when (source) {
            AudioSource.MIC, AudioSource.INTERNAL -> captureChannelCount
            AudioSource.FILE -> 1
            AudioSource.DEMO -> 0
        }
        val inputEncoding = when {
            idle -> "none"
            source == AudioSource.FILE -> "Visualizer_8bit_waveform"
            source == AudioSource.DEMO -> "synthetic"
            else -> captureEncoding
        }
        val fallback = if (idle) "zero-valued idle frame" else "none"
        val result = sourceFrame.copy(
            frameId = analysisCounter.incrementAndGet(),
            sourceName = source.name,
            sampleStartId = sampleRange.first,
            sampleEndId = sampleRange.second,
            sampleRateHz = sourceFrame.sampleRateHz,
            requestedFftSize = fftSize,
            sensitivity = sens,
            sampleCapturedAtNs = sampleRange.third,
            inputChannelCount = inputChannels,
            inputChannelMask = if (idle || source == AudioSource.FILE) 0 else captureChannelMask,
            inputEncoding = inputEncoding,
            inputImplementation = inputImplementation,
            inputFallback = fallback,
            pcmRawOrProcessed = if (idle) {
                "no input; zero-valued analysis frame"
            } else if (source == AudioSource.MIC || source == AudioSource.INTERNAL) {
                "captured PCM before analysis; downstream waveform/FFT is processed"
            } else if (source == AudioSource.FILE) {
                "Visualizer waveform samples; not raw player PCM"
            } else "no captured PCM",
            milkdropAudio = sourceFrame.milkdropAudio?.copy(
                analysisFrameId = analysisCounter.get(),
                sourceName = source.name,
                sampleStartId = maxOf(sampleRange.first, sampleRange.second - sourceFrame.milkdropAudio.left.size),
                sampleEndId = sampleRange.second,
                requestedFftSize = fftSize,
                effectiveFftSize = sourceFrame.effectiveFftSize ?: 0,
                sensitivity = sens,
                intensity = sourceFrame.intensity,
                channelMask = captureChannelMask,
                encoding = inputEncoding,
                implementation = inputImplementation,
                fallback = fallback,
                pcmRawOrProcessed = "sensitivity gain/normalization applied by signalFrame",
                sampleCapturedAtNs = sampleRange.third,
            ),
        )
        return result
    }

    private fun render(nowMs: Long, sens: Float, milkdrop: Boolean): Frame = when (source) {
        AudioSource.DEMO -> synthFrame(nowMs, sens)
        AudioSource.MIC, AudioSource.INTERNAL -> {
            val n = fftSize
            val internal = source == AudioSource.INTERNAL
            val stereo = captureChannelCount == 2
            val startId: Long
            val endId: Long
            val capturedNs: Long
            val (left, right) = synchronized(lock) {
                startId = latestSampleStartId
                endId = latestSampleEndId
                capturedNs = latestSampleCaptureNs
                val count = min(n, latestSampleCount)
                latestLeft.copyOf(count) to if (stereo) latestRight.copyOf(count) else null
            }
            val rate = if (internal) INTERNAL_RATE else micSampleRate
            val frame = signalFrame(left, right, rate.toFloat(), sens, n, milkdrop)
            if (internal && nowMs - lastInternalFrameDiagMs >= 3000L) {
                lastInternalFrameDiagMs = nowMs
                CaptureDiagnostics.info(
                    TAG,
                    "internal frame: input=AudioRecord, " +
                        "samples=${left.size}, fft=${frame.effectiveFftSize}, " +
                        "intensity=${frame.intensity}",
                )
            }
            frame.copy(sampleStartId = startId, sampleEndId = endId, sampleCapturedAtNs = capturedNs)
        }
        AudioSource.FILE -> if (isPlaying()) fileFrame(sens, milkdrop) else silentFrame()
    }

    private fun synthFrame(nowMs: Long, sens: Float) =
        Frame(Synth.spectrum(nowMs, BARS, sens), Synth.wave(nowMs, WAVE, sens))

    // ---- sources ------------------------------------------------------------

    private fun startMic() {
        // Keep Android's default route and try two channels before falling back to one.
        val handle = OboeMicrophone.open(0, 2).takeIf { it != 0L } ?: OboeMicrophone.open(0, 1)
        check(handle != 0L) { "Android could not open a microphone stream" }
        try {
            val format = OboeMicrophone.info(handle)
            val (rate, channels, deviceId, burst, buffer) = format.toList()
            micSampleRate = rate
            captureChannelCount = channels
            captureChannelMask = 0 // Oboe reports a channel count, not an AudioRecord input mask.
            captureEncoding = "PCM_FLOAT"
            val streamId = streamCounter.incrementAndGet()
            val micFields = micStreamFields(streamId, rate, channels, deviceId, burst, buffer, format[5])
            CaptureDiagnostics.info(TAG, "Oboe microphone: $micFields")
            DiagnosticsSession.event("audio_stream_started", micFields)
            running = true
            micReader = Thread({
                try {
                    readMicrophone(handle, streamId, rate, channels, micFields)
                } finally {
                    OboeMicrophone.close(handle)
                }
            }, "lumen-oboe-reader").apply { isDaemon = true }
            micReader!!.start()
        } catch (error: Exception) {
            OboeMicrophone.close(handle)
            throw error
        }
    }

    private fun micStreamFields(
        streamId: Long, rate: Int, channels: Int, deviceId: Int, burst: Int, buffer: Int, sharing: Int,
    ): Map<String, String> {
        val physicalMics = runCatching {
            context.getSystemService(AudioManager::class.java)?.microphones
        }.getOrNull()
        val builtInMics = physicalMics?.count {
            it.location == android.media.MicrophoneInfo.LOCATION_MAINBODY ||
                it.location == android.media.MicrophoneInfo.LOCATION_MAINBODY_MOVABLE
        }
        return mapOf(
            "streamId" to streamId.toString(),
            "source" to "MIC",
            "implementation" to "Microphone_Oboe",
            "sampleRateHz" to rate.toString(),
            "configuredChannels" to channels.toString(),
            "stereoStreamOpened" to (channels == 2).toString(),
            "reportedPhysicalMicrophones" to (physicalMics?.size?.toString() ?: "unavailable"),
            "reportedBuiltInMicrophones" to (builtInMics?.toString() ?: "unavailable"),
            "physicalMicMapping" to "not_exposed_by_stream",
            "routeDeviceId" to deviceId.toString(),
            "framesPerBurst" to burst.toString(),
            "bufferFrames" to buffer.toString(),
            "sharingMode" to sharing.toString(),
            "inputPresetRequested" to "Unprocessed",
            "captureEncoding" to "PCM_FLOAT",
            "diagnosticsWavEncoding" to "PCM_16BIT_quantized_from_float",
        )
    }

    private fun readMicrophone(
        handle: Long, streamId: Long, rate: Int, channels: Int, micFields: Map<String, String>,
    ) {
        var nextDiagnosticsNs = 0L
        val samples = FloatArray(FFT_OPTIONS.first() * channels)
        while (running && micReader === Thread.currentThread()) {
            val read = OboeMicrophone.read(handle, samples)
            if (!running || micReader !== Thread.currentThread()) return
            val now = System.nanoTime()
            if (now >= nextDiagnosticsNs && DiagnosticsSession.isActive()) {
                DiagnosticsSession.event("microphone_input_observed", micFields)
                nextDiagnosticsNs = now + 1_000_000_000L
            }
            val dropped = OboeMicrophone.takeDroppedFrames(handle)
            if (dropped > 0) {
                synchronized(lock) {
                    if (!running || micReader !== Thread.currentThread()) return
                    sampleCounter.addAndGet(dropped)
                    latestSampleCount = 0
                }
                DiagnosticsSession.event("microphone_ring_overrun", mapOf(
                    "streamId" to streamId.toString(), "droppedFrames" to dropped.toString(),
                ))
            }
            if (read < 0) {
                DiagnosticsSession.event("audio_read_error", mapOf(
                    "streamId" to streamId.toString(), "source" to "MIC", "readResult" to read.toString(),
                ))
                synchronized(lock) {
                    if (micReader === Thread.currentThread()) latestSampleCount = 0
                }
                onStatus?.invoke("Microphone capture stopped. Toggle the mic to retry.")
                return
            }
            if (read == 0) {
                try { Thread.sleep(2) } catch (_: InterruptedException) { return }
                continue
            }
            val frames = read / channels
            val endId = synchronized(lock) {
                if (!running || micReader !== Thread.currentThread()) return
                val retained = min(latestSampleCount, fftSize - frames).coerceAtLeast(0)
                latestLeft.copyInto(latestLeft, 0, latestSampleCount - retained, latestSampleCount)
                latestRight.copyInto(latestRight, 0, latestSampleCount - retained, latestSampleCount)
                for (i in 0 until frames) {
                    latestLeft[retained + i] = samples[i * channels]
                    latestRight[retained + i] = if (channels == 2) samples[i * channels + 1] else samples[i]
                }
                latestSampleCount = retained + frames
                publishFresh(retained, frames, rate)
                sampleCounter.addAndGet(frames.toLong()).also { end ->
                    latestSampleStartId = end - latestSampleCount
                    latestSampleEndId = end
                    latestSampleCaptureNs = System.nanoTime()
                }
            }
            if (DiagnosticsSession.isActive()) {
                // The existing diagnostics WAV schema stores PCM16. Rendering uses the original floats.
                val pcm = ShortArray(read) { i ->
                    (samples[i].coerceIn(-1f, 1f) * 32768).roundToInt().coerceIn(-32768, 32767).toShort()
                }
                DiagnosticsSession.recordAudioRead(
                    streamId, "MIC", endId - frames, endId, rate, channels, 0,
                    AudioFormat.ENCODING_PCM_16BIT, read, pcm,
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun buildInternal(proj: MediaProjection): AudioRecord {
        val minimumBytes = AudioRecord.getMinBufferSize(
            INTERNAL_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minimumBytes > 0) { "Unsupported system audio capture format (error $minimumBytes)" }
        val requestedBufferBytes = minimumBytes * 2
        val config = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        CaptureDiagnostics.info(
            TAG,
            "Playback capture configured: usages=MEDIA,GAME,UNKNOWN; sampleRate=$INTERNAL_RATE; channels=stereo; encoding=PCM16",
        )
        if (DiagnosticsSession.isActive()) {
            DiagnosticsSession.event("playback_capture_configuration", mapOf(
                "matchingUsages" to "MEDIA,GAME,UNKNOWN",
                "systemCapturePolicy" to "not_measured",
                "projectionActive" to "true",
                "channelMaskRequested" to "CHANNEL_IN_STEREO",
                "encodingRequested" to "PCM_16BIT",
                "sampleRateRequestedHz" to INTERNAL_RATE.toString(),
                "minimumBufferBytes" to minimumBytes.toString(),
                "requestedBufferBytes" to requestedBufferBytes.toString(),
            ))
        }
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(INTERNAL_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(format)
            .setBufferSizeInBytes(requestedBufferBytes)
            .build()
    }

    /** Message for the UI from the capture thread, or null to clear it. */
    @Volatile var onStatus: ((String?) -> Unit)? = null

    private fun startRecord(rec: AudioRecord) {
        record = rec
        val streamId = streamCounter.incrementAndGet()
        running = true
        val ch = rec.format.channelCount.coerceAtLeast(1)
        val internal = source == AudioSource.INTERNAL
        rec.startRecording()
        check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "AudioRecord did not start" }
        captureChannelCount = ch
        val captureRate = rec.format.sampleRate
        captureChannelMask = rec.format.channelMask
        captureEncoding = if (rec.format.encoding == AudioFormat.ENCODING_PCM_16BIT) "PCM_16BIT" else
            "encoding_${rec.format.encoding}"
        if (DiagnosticsSession.isActive()) {
            DiagnosticsSession.event("audio_stream_started", mapOf(
                "streamId" to streamId.toString(),
                "source" to source.name,
                "implementation" to if (internal) "AudioPlaybackCapture_AudioRecord" else "Microphone_Oboe",
                "requestedSampleRateHz" to INTERNAL_RATE.toString(),
                "configuredSampleRateHz" to rec.format.sampleRate.toString(),
                "configuredChannels" to ch.toString(),
                "channelMask" to rec.format.channelMask.toString(),
                "encoding" to rec.format.encoding.toString(),
                "bufferFrames" to rec.bufferSizeInFrames.toString(),
                "bufferBytesDerived" to (rec.bufferSizeInFrames * ch * 2).toString(),
                "audioRecordState" to rec.state.toString(),
                "permissionGranted" to "true",
                "rawPcmExport" to DiagnosticsSession.isCapturedAudioEnabled().toString(),
                "routedDeviceType" to (rec.routedDevice?.type?.toString() ?: "unavailable"),
                "routedDeviceProductName" to (rec.routedDevice?.productName?.toString() ?: "unavailable"),
            ))
        }
        if (internal) {
            CaptureDiagnostics.info(
                TAG,
                "internal AudioRecord started: state=${rec.state}, channels=$ch, " +
                    "sampleRate=${rec.format.sampleRate}, bufferFrames=${rec.bufferSizeInFrames}",
            )
        }
        thread = Thread {
            val buf = ShortArray(MAX_FFT * 2)
            var lastSound = System.currentTimeMillis()
            var lastReadDiag = lastSound
            var lastTimestampDiag = lastSound
            var readCalls = 0
            var zeroReads = 0
            var shortValuesRead = 0L
            var highestPeak = 0
            var audibleReads = 0
            var warned = false
            while (running && thread === Thread.currentThread()) {
                val n = fftSize
                // Keep audio delivery independent of the chosen FFT resolution.
                val r = rec.read(buf, 0, min(n, 256) * ch)
                if (!running || thread !== Thread.currentThread()) break
                readCalls++
                if (r < 0) {
                    CaptureDiagnostics.error(TAG, "AudioRecord.read failed: $r")
                    DiagnosticsSession.event("audio_read_error", mapOf(
                        "source" to "INTERNAL", "streamId" to streamId.toString(), "readResult" to r.toString()
                    ))
                    onStatus?.invoke("Capture stopped (error $r). Try Internal again.")
                    break
                }
                if (r == 0) {
                    zeroReads++
                } else {
                    shortValuesRead += r
                    val frames = r / ch
                    var acceptedRead = false
                    var peak = 0
                    val collectMetrics = DiagnosticsSession.isActive()
                    synchronized(lock) {
                        if (!running || thread !== Thread.currentThread() || n != fftSize) return@synchronized
                        val count = min(frames, n)
                        val endId = sampleCounter.addAndGet(frames.toLong())
                        val retained = min(latestSampleCount, n - count)
                        latestLeft.copyInto(latestLeft, 0, latestSampleCount - retained, latestSampleCount)
                        latestRight.copyInto(latestRight, 0, latestSampleCount - retained, latestSampleCount)
                        latestSampleStartId = endId - count - retained
                        latestSampleEndId = endId
                        latestSampleCaptureNs = System.nanoTime()
                        acceptedRead = true
                        for (i in 0 until count) {
                            val left = buf[i * ch].toInt()
                            val right = if (ch > 1) buf[i * ch + 1].toInt() else left
                            val leftFloat = left / 32768f
                            val rightFloat = right / 32768f
                            latestLeft[retained + i] = leftFloat
                            latestRight[retained + i] = rightFloat
                            peak = max(peak, max(abs(left), abs(right)))
                        }
                        latestSampleCount = retained + count
                        publishFresh(retained, count, captureRate)
                    }
                    if (collectMetrics && acceptedRead && frames > 0) {
                        val endId = sampleCounter.get()
                        DiagnosticsSession.recordAudioRead(
                            streamId, source.name, endId - frames, endId, rec.format.sampleRate,
                            ch, rec.format.channelMask, rec.format.encoding, r, buf.copyOf(frames * ch),
                        )
                    }
                    highestPeak = max(highestPeak, peak)
                    if (peak > CAPTURE_SIGNAL_THRESHOLD * 32768f) audibleReads++
                    if (peak > CAPTURE_SIGNAL_THRESHOLD * 32768f) {
                        lastSound = System.currentTimeMillis()
                        if (warned) { warned = false; onStatus?.invoke(null) }
                    } else if (internal && !warned && System.currentTimeMillis() - lastSound > 4000) {
                        warned = true
                        CaptureDiagnostics.warn(TAG, "internal capture silent for 4s")
                        onStatus?.invoke("No internal audio captured. Play music in an app that allows capture.")
                    }
                }

                val now = System.currentTimeMillis()
                if (DiagnosticsSession.isActive() && now - lastTimestampDiag >= 2000L) {
                    val timestamp = AudioTimestamp()
                    val result = rec.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC)
                    DiagnosticsSession.event("audio_clock_anchor", mapOf(
                        "streamId" to streamId.toString(),
                        "timestampStatus" to result.toString(),
                        "framePosition" to if (result == AudioRecord.SUCCESS) timestamp.framePosition.toString() else "unavailable",
                        "audioTimestampNs" to if (result == AudioRecord.SUCCESS) timestamp.nanoTime.toString() else "unavailable",
                        "timebase" to "MONOTONIC",
                    ))
                    lastTimestampDiag = now
                }
                if (internal && now - lastReadDiag >= 3000L) {
                    CaptureDiagnostics.info(
                        TAG,
                        "internal reads: calls=$readCalls, zero=$zeroReads, shortValues=$shortValuesRead, " +
                            "maxPeak=$highestPeak/32768, audibleReads=$audibleReads",
                    )
                    lastReadDiag = now
                    readCalls = 0
                    zeroReads = 0
                    shortValuesRead = 0L
                    highestPeak = 0
                    audibleReads = 0
                }
            }
        }.apply { isDaemon = true }
        thread?.start()
    }

    private fun startFile(uri: Uri) {
        val mp = MediaPlayer().apply {
            setDataSource(context, uri)
            prepare()
            start()
        }
        player = mp
        rebuildVisualizer()
    }

    private fun rebuildVisualizer() {
        val p = player ?: return
        try {
            viz?.release()
            viz = null
            resetFileAudio()
            val range = Visualizer.getCaptureSizeRange()
            viz = Visualizer(p.audioSessionId).apply {
                captureSize = min(MAX_FFT, range[1]).coerceAtLeast(range[0])
                setEnabled(true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "visualizer failed", e)
        }
    }

    // ---- frame helpers ------------------------------------------------------

    private fun silentFrame() = Frame(FloatArray(BARS), FloatArray(WAVE) { 0.5f })

    private fun fileFrame(sens: Float, milkdrop: Boolean): Frame {
        val effect = viz ?: return silentFrame()
        if (effect.getWaveForm(fileWave) != Visualizer.SUCCESS) {
            return Frame(FloatArray(BARS), FloatArray(WAVE) { 0.5f })
        }
        val samples = FloatArray(effect.captureSize) { i ->
            ((fileWave[i].toInt() and 0xFF) - 128) / 128f
        }
        val captureNow = System.nanoTime()
        val rate = effect.samplingRate / 1000
        // Visualizer snapshots overlap. Advance by the estimated fresh tail,
        // never by the entire snapshot on every display callback.
        val sampleEndId = synchronized(lock) {
            val fresh = fileClock.count(captureNow, rate, samples.size)
            if (fresh > 0) pcmSink?.submitPcm(samples, samples.size - fresh, fresh, rate)
            visualizerSampleCounter.addAndGet(fresh.toLong())
        }
        val sampleStartId = (sampleEndId - samples.size).coerceAtLeast(0L)
        if (DiagnosticsSession.isActive() && captureNow - lastFileFrameDiagNs >= 100_000_000L) {
            lastFileFrameDiagNs = captureNow
            DiagnosticsSession.event("file_visualizer_sample", mapOf(
                "source" to "FILE",
                "implementation" to "android.media.audiofx.Visualizer waveform",
                "positionMs" to (player?.currentPosition?.toString() ?: "unavailable"),
                "captureTimestampNs" to captureNow.toString(),
                "captureSamples" to samples.size.toString(),
                "sampleStartId" to sampleStartId.toString(),
                "sampleEndId" to sampleEndId.toString(),
                "samplingRateHz" to (effect.samplingRate / 1000f).toString(),
                "channels" to "mono_visualizer_output",
                "rawPcmExport" to "disabled",
            ))
        }
        val requestedFftSize = fftSize
        val sample = if (BuildConfig.DEBUG) player?.let {
            FilePlaybackSample(it.currentPosition, System.nanoTime(), requestedFftSize, sens)
        } else null
        val frame = signalFrame(samples, null, effect.samplingRate / 1000f, sens, requestedFftSize, milkdrop)
        val instrumentedFrame = frame.copy(
            sampleStartId = sampleStartId,
            sampleEndId = sampleEndId,
            sampleCapturedAtNs = captureNow,
            inputChannelCount = 1,
            inputEncoding = "Visualizer_8bit_waveform",
            inputImplementation = "android.media.audiofx.Visualizer_waveform",
            pcmRawOrProcessed = "Visualizer waveform samples; not raw player PCM",
        )
        return if (sample != null) instrumentedFrame.copy(filePlaybackSample = sample) else instrumentedFrame
    }


    private fun signalFrame(
        left: FloatArray,
        right: FloatArray?,
        sampleRate: Float,
        sensitivity: Float,
        requestedFftSize: Int,
        milkdrop: Boolean,
    ): Frame {
        val available = min(left.size, right?.size ?: left.size)
        val fftLength = Integer.highestOneBit(min(requestedFftSize, available))
        if (fftLength < 4) return Frame(FloatArray(BARS), FloatArray(WAVE) { 0.5f })

        val leftWindow = left.copyOfRange(left.size - fftLength, left.size)
        val rightWindow = right?.copyOfRange(right.size - fftLength, right.size)
        val magnitudes = Fft.magnitudes(leftWindow)
        var separated: StereoVisualFeatures? = null
        if (rightWindow != null) {
            val rightMagnitudes = Fft.magnitudes(rightWindow)
            separated = when (stereoAnalysisMode) {
                StereoAnalysis.BANDS -> StereoVisualFeatures(
                    leftFeatures.bands(magnitudes, sampleRate / fftLength, sensitivity, elapsedMs),
                    rightFeatures.bands(rightMagnitudes, sampleRate / fftLength, sensitivity, elapsedMs),
                )
                StereoAnalysis.NONE -> null
            }
            for (i in magnitudes.indices) {
                val l = magnitudes[i]
                val r = rightMagnitudes[i]
                magnitudes[i] = sqrt((l * l + r * r) * 0.5f)
            }
        }
        val leftWave = sampleWave(leftWindow)
        val rightWave = rightWindow?.let(::sampleWave)
        val peak = max(leftWave.maxOf { abs(it) }, rightWave?.maxOf { abs(it) } ?: 0f)
        // Use one gain for both traces so stereo balance is preserved.
        val gain = AudioResponse.waveGain(peak, sensitivity)
        return Frame(
            audioFeatures.bands(magnitudes, sampleRate / fftLength, sensitivity, elapsedMs),
            centerWave(leftWave, gain),
            rightWave?.let { centerWave(it, gain) },
            effectiveFftSize = fftLength,
            milkdropAudio = if (milkdrop) {
                val limit = max(1f, max(leftWindow.maxOf { abs(it) }, rightWindow?.maxOf { abs(it) } ?: 0f) * sensitivity)
                val gain = sensitivity / limit
                for (i in leftWindow.indices) leftWindow[i] *= gain
                if (rightWindow != null) {
                    for (i in rightWindow.indices) rightWindow[i] *= gain
                }
                MilkdropAudio(leftWindow, rightWindow, sampleRate)
            } else null,
            spectrum = if (milkdrop) audioFeatures.spectrum(magnitudes, sensitivity, elapsedMs) else FloatArray(0),
            sampleRateHz = sampleRate.toInt(),
            stereoVisualFeatures = separated,
        )
    }

    private fun sampleWave(samples: FloatArray): FloatArray =
        FloatArray(WAVE) { i -> samples[i * (samples.size - 1) / (WAVE - 1)] }

    private fun centerWave(samples: FloatArray, gain: Float): FloatArray {
        for (i in samples.indices) samples[i] = (0.5f + samples[i] * gain).coerceIn(0f, 1f)
        return samples
    }
}
