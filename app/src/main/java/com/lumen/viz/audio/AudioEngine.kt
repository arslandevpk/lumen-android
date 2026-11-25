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
import kotlin.math.sqrt

data class Frame(val bars: FloatArray, val wave: FloatArray)

class AudioEngine(private val context: Context) {

    companion object {
        const val MAX_FFT = 2048
        const val BARS = 48
        const val WAVE = 256
        val FFT_OPTIONS = intArrayOf(512, 1024, 2048)
        private const val RATE = 44100
        private const val TAG = "Lumen"
        // Same mapping as the web AnalyserNode: minDecibels -92, maxDecibels -18.
        private const val MIN_DB = -92f
        private const val MAX_DB = -18f
        // Fast attack so bars follow the beat; slower release so they fall smoothly.
        private const val ATTACK = 0.6f
        private const val RELEASE = 0.15f
    }

    @Volatile var fftSize = 1024
        private set

    private val lock = Any()
    private val latest = FloatArray(MAX_FFT)
    private val smooth = FloatArray(MAX_FFT / 2)
    @Volatile private var running = false
    @Volatile private var source = AudioSource.DEMO
    @Volatile private var idle = false

    private var record: AudioRecord? = null
    @Volatile private var thread: Thread? = null
    private var player: MediaPlayer? = null
    private var viz: Visualizer? = null
    private val fileFft = ByteArray(MAX_FFT)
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
        return try {
            when (src) {
                AudioSource.DEMO -> null
                AudioSource.MIC -> { startRecord(buildMic()); null }
                AudioSource.INTERNAL -> {
                    val proj: MediaProjection = ProjectionService.projection
                        ?: return "Screen capture not granted"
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
            Log.e(TAG, "start $src failed", e)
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
        player?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        player = null
        synchronized(lock) { latest.fill(0f) }
    }

    /** Applies immediately to mic/internal, and rebuilds the file visualizer if one is playing. */
    fun setFftSize(n: Int) {
        fftSize = n.coerceIn(128, MAX_FFT)
        if (source == AudioSource.FILE && player != null) rebuildVisualizer()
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

    fun frame(nowMs: Long, sens: Float): Frame =
        if (idle) Frame(FloatArray(BARS), FloatArray(WAVE) { 0.5f })
        else render(nowMs, sens)

    private fun render(nowMs: Long, sens: Float): Frame = when (source) {
        AudioSource.DEMO -> synthFrame(nowMs, sens)
        AudioSource.MIC, AudioSource.INTERNAL -> {
            val n = fftSize
            val s = synchronized(lock) { latest.copyOf(n) }
            val mags = smoothed(Fft.magnitudes(s))
            Frame(barsFrom(toBytes(mags), sens), waveFrom(s, n))
        }
        AudioSource.FILE -> if (isPlaying()) fileFrame(sens) else synthFrame(nowMs, sens)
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
        thread = Thread {
            val buf = ShortArray(MAX_FFT * 2)
            var lastSound = System.currentTimeMillis()
            var warned = false
            while (running && thread === Thread.currentThread()) {
                val n = fftSize
                val r = rec.read(buf, 0, n * ch)
                if (!running || thread !== Thread.currentThread()) break
                if (r < 0) {
                    Log.e(TAG, "AudioRecord.read failed: $r")
                    onStatus?.invoke("Capture stopped (error $r). Try Internal again.")
                    break
                }
                if (r == 0) continue
                val frames = r / ch
                var peak = 0
                synchronized(lock) {
                    for (i in 0 until min(frames, n)) {
                        val left = buf[i * ch].toInt()
                        val right = if (ch > 1) buf[i * ch + 1].toInt() else left
                        val v = if (abs(left) >= abs(right)) left else right
                        latest[i] = v / 32768f
                        if (abs(v) > peak) peak = abs(v)
                    }
                }
                if (peak > 40) {
                    lastSound = System.currentTimeMillis()
                    if (warned) { warned = false; onStatus?.invoke(null) }
                } else if (internal && !warned && System.currentTimeMillis() - lastSound > 4000) {
                    warned = true
                    Log.w(TAG, "internal capture silent for 4s")
                    onStatus?.invoke("No internal audio captured. Play music in an app that allows capture.")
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

    private fun fileFrame(sens: Float): Frame {
        val v = viz ?: return synthFrame(System.currentTimeMillis(), sens)
        val cap = v.captureSize
        v.getFft(fileFft)
        v.getWaveForm(fileWave)
        val mags = FloatArray(cap / 2) { k ->
            val re = fileFft[2 * k].toFloat()
            val im = fileFft[2 * k + 1].toFloat()
            sqrt(re * re + im * im) / 128f / (cap / 2f)
        }
        val step = max(1, cap / WAVE)
        val wave = FloatArray(WAVE) { ((fileWave[it * step].toInt() and 0xFF) / 255f) }
        return Frame(barsFrom(toBytes(smoothed(mags)), sens), wave)
    }

    /** Per-bin attack/release smoothing on linear magnitudes. */
    private fun smoothed(cur: FloatArray): FloatArray {
        for (i in cur.indices) {
            val k = if (cur[i] > smooth[i]) ATTACK else RELEASE
            smooth[i] += (cur[i] - smooth[i]) * k
        }
        return smooth
    }

    /** Linear magnitudes -> 0..255 bytes using the web's dB range. */
    private fun toBytes(mags: FloatArray): ByteArray = ByteArray(mags.size) { i ->
        val db = 20f * log10(max(mags[i], 1e-9f))
        ((db - MIN_DB) / (MAX_DB - MIN_DB) * 255f).coerceIn(0f, 255f).toInt().toByte()
    }

    /** Port of web logAverage(), then sensitivity with a 20% response boost. */
    private fun barsFrom(bytes: ByteArray, sens: Float): FloatArray {
        val out = FloatArray(BARS)
        val n = bytes.size
        for (i in 0 until BARS) {
            val t0 = i.toFloat() / BARS
            val t1 = (i + 1).toFloat() / BARS
            val lo = (t0 * t0 * n).toInt()
            val hi = max(lo + 1, (t1 * t1 * n).toInt())
            var sum = 0
            for (j in lo until min(hi, n)) sum += bytes[j].toInt() and 0xFF
            val v = (sum / (255f * (hi - lo)) * sens * 1.20f).coerceIn(0f, 1f)
            out[i] = v.pow(0.85f)
        }
        return out
    }

    /** Time-domain wave from raw samples (-1..1) mapped to 0..1. */
    private fun waveFrom(s: FloatArray, n: Int): FloatArray {
        val step = max(1, n / WAVE)
        return FloatArray(WAVE) { ((s[it * step] + 1f) / 2f).coerceIn(0f, 1f) }
    }
}
