package com.lumen.viz.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.Visualizer
import android.media.projection.MediaProjection
import android.net.Uri
import android.util.Log
import com.lumen.viz.model.AudioSource
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class MilkdropAudio(
    val left: FloatArray,
    val right: FloatArray?,
    val sampleRate: Float,
)

data class Frame(
    val bars: FloatArray,
    val wave: FloatArray,
    val rightWave: FloatArray? = null,
    val effectiveFftSize: Int? = null,
    val milkdropAudio: MilkdropAudio? = null,
    val spectrum: FloatArray = FloatArray(0),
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
        private const val RATE = 44100
        private const val TAG = "Lumen"
    }

    @Volatile var fftSize = 1024
        private set

    private val lock = Any()
    private val latestLeft = FloatArray(MAX_FFT)
    private val latestRight = FloatArray(MAX_FFT)
    private var latestSampleCount = 0
    private val smooth = FloatArray(BARS)
    private val smoothSpectrum = FloatArray(128)
    private var lastInternalFrameDiagMs = 0L
    private var lastFrameMs: Long? = null
    private var elapsedMs = 1000f / 90f
    @Volatile private var running = false
    @Volatile private var source = AudioSource.DEMO
    @Volatile private var idle = false

    private var record: AudioRecord? = null
    @Volatile private var thread: Thread? = null
    private var player: MediaPlayer? = null
    private var viz: Visualizer? = null
    @Volatile private var outputMixHasSignal = false
    private val fileWave = ByteArray(MAX_FFT)

    /** Silent state: no audio flowing, so bars sit at zero. */
    fun goIdle() {
        stop()
        idle = true
    }

    /** Returns null on success, or an error message for the UI. */
    fun start(src: AudioSource, fileUri: Uri? = null): String? {
        val err = startSource(src, fileUri)
        idle = err != null
        return err
    }

    private fun startSource(src: AudioSource, fileUri: Uri?): String? {
        stop()
        source = src
        smooth.fill(0f)
        smoothSpectrum.fill(0f)
        lastFrameMs = null
        return try {
            when (src) {
                AudioSource.DEMO -> null
                AudioSource.MIC -> { startRecord(buildMic()); null }
                AudioSource.INTERNAL -> {
                    val proj: MediaProjection = ProjectionService.projection
                        ?: run {
                            CaptureDiagnostics.warn(TAG, "Internal audio requested without an active projection")
                            return "Screen capture not granted"
                        }
                    startRecord(buildInternal(proj))
                    attachOutputMixVisualizer()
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
        try { record?.stop() } catch (_: Exception) {}
        record?.release()
        record = null
        thread = null
        try { viz?.setEnabled(false) } catch (_: Exception) {}
        viz?.release()
        viz = null
        outputMixHasSignal = false
        player?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        player = null
        synchronized(lock) {
            latestLeft.fill(0f)
            latestRight.fill(0f)
            latestSampleCount = 0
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
        if (source == AudioSource.INTERNAL && record != null) attachOutputMixVisualizer()
    }

    // ---- file playback controls (used by the transport bar) -----------------

    fun isLive(): Boolean = record != null || player != null

    fun isPlaying(): Boolean = try { player?.isPlaying == true } catch (_: Exception) { false }

    fun togglePlay() {
        val p = player ?: return
        try {
            if (p.isPlaying) {
                p.pause()
            } else {
                if (p.duration > 0 && p.currentPosition >= p.duration - 50) p.seekTo(0)
                p.start()
            }
        } catch (_: Exception) {}
    }

    fun seekRatio(r: Float) {
        val p = player ?: return
        try { p.seekTo((r.coerceIn(0f, 1f) * p.duration).toInt()) } catch (_: Exception) {}
    }

    /** Returns (positionMs, durationMs). */
    fun position(): Pair<Int, Int> {
        val p = player ?: return 0 to 0
        return try { p.currentPosition to p.duration.coerceAtLeast(0) } catch (_: Exception) { 0 to 0 }
    }

    // ---- per-frame output ---------------------------------------------------

    fun frame(nowMs: Long, sens: Float, milkdrop: Boolean = false): Frame {
        elapsedMs = lastFrameMs?.let { (nowMs - it).coerceAtLeast(0L).toFloat() } ?: (1000f / 90f)
        lastFrameMs = nowMs
        return if (idle) Frame(FloatArray(BARS), FloatArray(WAVE) { 0.5f })
        else render(nowMs, sens, milkdrop)
    }

    private fun render(nowMs: Long, sens: Float, milkdrop: Boolean): Frame = when (source) {
        AudioSource.DEMO -> synthFrame(nowMs, sens)
        AudioSource.MIC, AudioSource.INTERNAL -> {
            val n = fftSize
            val stereo = source == AudioSource.INTERNAL
            val (left, right) = synchronized(lock) {
                val count = min(n, latestSampleCount)
                latestLeft.copyOf(count) to if (stereo) latestRight.copyOf(count) else null
            }
            val mix = if (right != null && left.none(::hasSignal) && right.none(::hasSignal)) {
                readOutputMix()
            } else {
                null
            }
            if (stereo) outputMixHasSignal = mix != null
            val frame = if (mix != null) {
                signalFrame(mix, null, viz?.samplingRate?.div(1000f) ?: RATE.toFloat(), sens, n, milkdrop)
            } else {
                signalFrame(left, right, RATE.toFloat(), sens, n, milkdrop)
            }
            if (stereo && nowMs - lastInternalFrameDiagMs >= 3000L) {
                lastInternalFrameDiagMs = nowMs
                CaptureDiagnostics.info(
                    TAG,
                    "internal frame: input=${if (mix != null) "output-mix fallback" else "AudioRecord"}, " +
                        "samples=${mix?.size ?: left.size}, fft=${frame.effectiveFftSize}, " +
                        "intensity=${frame.intensity}",
                )
            }
            frame
        }
        AudioSource.FILE -> if (isPlaying()) fileFrame(sens, milkdrop) else synthFrame(nowMs, sens)
    }

    private fun synthFrame(nowMs: Long, sens: Float) =
        Frame(Synth.spectrum(nowMs, BARS, sens), Synth.wave(nowMs, WAVE, sens))

    // ---- sources ------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun buildMic(): AudioRecord {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioRecord(
            MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, MAX_FFT * 4)
        )
    }

    @SuppressLint("MissingPermission")
    private fun buildInternal(proj: MediaProjection): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        CaptureDiagnostics.info(
            TAG,
            "Playback capture configured: usages=MEDIA,GAME,UNKNOWN; sampleRate=$RATE; channels=stereo; encoding=PCM16",
        )
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(format)
            .setBufferSizeInBytes(MAX_FFT * 32)
            .build()
    }

    /** Message for the UI from the capture thread, or null to clear it. */
    @Volatile var onStatus: ((String?) -> Unit)? = null

    private fun startRecord(rec: AudioRecord) {
        record = rec
        running = true
        val ch = rec.format.channelCount.coerceAtLeast(1)
        val internal = source == AudioSource.INTERNAL
        rec.startRecording()
        check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "AudioRecord did not start" }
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
            var readCalls = 0
            var zeroReads = 0
            var shortValuesRead = 0L
            var highestPeak = 0
            var audibleReads = 0
            var warned = false
            while (running && thread === Thread.currentThread()) {
                val n = fftSize
                val r = rec.read(buf, 0, n * ch)
                if (!running || thread !== Thread.currentThread()) break
                readCalls++
                if (r < 0) {
                    CaptureDiagnostics.error(TAG, "AudioRecord.read failed: $r")
                    onStatus?.invoke("Capture stopped (error $r). Try Internal again.")
                    break
                }
                if (r == 0) {
                    zeroReads++
                } else {
                    shortValuesRead += r
                    val frames = r / ch
                    var peak = 0
                    synchronized(lock) {
                        if (!running || thread !== Thread.currentThread() || n != fftSize) return@synchronized
                        val count = min(frames, n)
                        for (i in 0 until count) {
                            val left = buf[i * ch].toInt()
                            val right = if (ch > 1) buf[i * ch + 1].toInt() else left
                            latestLeft[i] = left / 32768f
                            latestRight[i] = right / 32768f
                            peak = max(peak, max(abs(left), abs(right)))
                        }
                        latestSampleCount = count
                    }
                    highestPeak = max(highestPeak, peak)
                    if (peak > CAPTURE_SIGNAL_THRESHOLD * 32768f) audibleReads++
                    if (peak > CAPTURE_SIGNAL_THRESHOLD * 32768f || (internal && outputMixHasSignal)) {
                        lastSound = System.currentTimeMillis()
                        if (warned) { warned = false; onStatus?.invoke(null) }
                    } else if (internal && !warned && System.currentTimeMillis() - lastSound > 4000) {
                        warned = true
                        CaptureDiagnostics.warn(TAG, "internal capture silent for 4s")
                        onStatus?.invoke("No internal audio captured. Play music in an app that allows capture.")
                    }
                }

                val now = System.currentTimeMillis()
                if (internal && now - lastReadDiag >= 3000L) {
                    CaptureDiagnostics.info(
                        TAG,
                        "internal reads: calls=$readCalls, zero=$zeroReads, shortValues=$shortValuesRead, " +
                            "maxPeak=$highestPeak/32768, audibleReads=$audibleReads, " +
                            "outputMixHasSignal=$outputMixHasSignal",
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

    private fun attachOutputMixVisualizer() {
        viz?.release()
        viz = null
        val effect = try {
            Visualizer(0)
        } catch (e: RuntimeException) {
            CaptureDiagnostics.warn(TAG, "Output-mix visualizer unavailable", e)
            return
        }
        try {
            val range = Visualizer.getCaptureSizeRange()
            check(effect.setCaptureSize(fftSize.coerceIn(range[0], min(range[1], MAX_FFT))) == Visualizer.SUCCESS)
            check(effect.setEnabled(true) == Visualizer.SUCCESS)
            viz = effect
        } catch (e: RuntimeException) {
            effect.release()
            CaptureDiagnostics.warn(TAG, "Could not enable output-mix visualizer", e)
        }
    }

    private fun readOutputMix(): FloatArray? {
        val effect = viz ?: return null
        val count = effect.captureSize
        if (effect.getWaveForm(fileWave) != Visualizer.SUCCESS) return null
        val samples = FloatArray(count) { i ->
            ((fileWave[i].toInt() and 0xFF) - 128) / 128f
        }
        return samples.takeIf { values -> values.any(::hasSignal) }
    }

    private fun rebuildVisualizer() {
        val p = player ?: return
        try {
            viz?.release()
            val range = Visualizer.getCaptureSizeRange()
            viz = Visualizer(p.audioSessionId).apply {
                captureSize = fftSize.coerceIn(range[0], range[1])
                setEnabled(true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "visualizer failed", e)
        }
    }

    // ---- frame helpers ------------------------------------------------------

    private fun fileFrame(sens: Float, milkdrop: Boolean): Frame {
        val effect = viz ?: return synthFrame(System.currentTimeMillis(), sens)
        if (effect.getWaveForm(fileWave) != Visualizer.SUCCESS) {
            return Frame(FloatArray(BARS), FloatArray(WAVE) { 0.5f })
        }
        val samples = FloatArray(effect.captureSize) { i ->
            ((fileWave[i].toInt() and 0xFF) - 128) / 128f
        }
        return signalFrame(samples, null, effect.samplingRate / 1000f, sens, fftSize, milkdrop)
    }

    private fun hasSignal(sample: Float): Boolean = abs(sample) > CAPTURE_SIGNAL_THRESHOLD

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
        if (rightWindow != null) {
            val rightMagnitudes = Fft.magnitudes(rightWindow)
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
        val gain = if (peak > CAPTURE_SIGNAL_THRESHOLD) 0.5f / peak else 0f
        return Frame(
            frequencyBands(magnitudes, sampleRate / fftLength, sensitivity),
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
            spectrum = if (milkdrop) frequencySpectrum(magnitudes, sensitivity) else FloatArray(0),
        )
    }

    private fun frequencySpectrum(magnitudes: FloatArray, sensitivity: Float): FloatArray {
        val gainDb = 20f * log10(sensitivity)
        val frameElapsedMs = elapsedMs
        return FloatArray(smoothSpectrum.size) { i ->
            val bin = ((i + 1f) * magnitudes.size / (smoothSpectrum.size + 1f))
                .toInt().coerceIn(1, magnitudes.lastIndex)
            val db = 20f * log10(max(magnitudes[bin], 1e-9f))
            val level = AudioResponse.level(db, gainDb)
            val rate = AudioResponse.weight(frameElapsedMs, rising = level > smoothSpectrum[i])
            smoothSpectrum[i] += (level - smoothSpectrum[i]) * rate
            smoothSpectrum[i]
        }
    }

    private fun frequencyBands(magnitudes: FloatArray, binHz: Float, sensitivity: Float): FloatArray {
        // Give the same screen positions to the same frequencies at every FFT size.
        val lowHz = 60f
        val highHz = min(12_000f, binHz * magnitudes.size)
        val logarithmicRange = highHz / lowHz
        val gainDb = 20f * log10(sensitivity)
        val attack = AudioResponse.weight(elapsedMs, rising = true)
        val release = AudioResponse.weight(elapsedMs, rising = false)
        return FloatArray(BARS) { i ->
            val start = lowHz * logarithmicRange.pow(i.toFloat() / BARS) / binHz
            val end = lowHz * logarithmicRange.pow((i + 1f) / BARS) / binHz
            val lo = start.roundToInt().coerceIn(1, magnitudes.lastIndex)
            val hi = end.roundToInt().coerceIn(lo + 1, magnitudes.size)
            var peak = 0f
            for (bin in lo until hi) peak = max(peak, magnitudes[bin])
            val db = 20f * log10(max(peak, 1e-9f))
            val response = AudioResponse.level(db, gainDb)
            val rate = if (response > smooth[i]) attack else release
            smooth[i] += (response - smooth[i]) * rate
            smooth[i]
        }
    }

    private fun sampleWave(samples: FloatArray): FloatArray =
        FloatArray(WAVE) { i -> samples[i * (samples.size - 1) / (WAVE - 1)] }

    private fun centerWave(samples: FloatArray, gain: Float): FloatArray {
        for (i in samples.indices) samples[i] = 0.5f + samples[i] * gain
        return samples
    }
}
