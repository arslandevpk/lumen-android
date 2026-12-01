package com.lumen.viz.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import com.lumen.viz.diagnostics.DiagnosticsSession

/**
 * Foreground service required by Android 14+ before MediaProjection can be used.
 * Holds the projection for the AudioPlaybackCapture internal source.
 */
class ProjectionService : Service() {

    companion object {
        var projection: MediaProjection? = null
            private set
        @Volatile private var service: ProjectionService? = null
        var onProjection: (() -> Unit)? = null
        var onCaptureEnded: ((String?) -> Unit)? = null

        fun startDiagnosticsRecording(file: File, onFailure: (String) -> Unit) {
            val active = service
            if (active == null) onFailure("Screen capture service is not active.")
            else active.startVideo(file, onFailure)
        }

        fun stopDiagnosticsRecording(reason: String? = null, onStopped: (() -> Unit)? = null) {
            val active = service
            if (active == null) onStopped?.invoke() else active.stopVideo(reason, onStopped)
        }

        fun start(context: Context, resultCode: Int, data: Intent) {
            val i = Intent(context, ProjectionService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
            context.startForegroundService(i)
        }
    }

    private val videoExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "lumen-screen-recorder")
    }
    private var videoRecorder: MediaRecorder? = null
    private var videoDisplay: VirtualDisplay? = null
    @Volatile private var videoRecording = false
    private val videoStarting = AtomicBoolean(false)
    private val stoppingVideo = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        service = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channelId = "capture"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, "Audio capture", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Lumen capture is active")
            .setContentText("Audio or the full display may be recorded")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        try {
            // Promote the service before obtaining the projection token.
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            CaptureDiagnostics.info("ProjectionService", "Foreground media-projection service started")
            val request = requireNotNull(intent)
            val data = requireNotNull(readData(request))
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = checkNotNull(mpm.getMediaProjection(request.getIntExtra("code", 0), data))
            CaptureDiagnostics.info("ProjectionService", "MediaProjection token acquired by foreground service")
            DiagnosticsSession.event("media_projection_started", mapOf(
                "foregroundService" to "true",
                "owner" to "ProjectionService",
                "audioCaptureAndScreenVideoMayShareProjection" to "true",
            ))
            val oldProjection = projection
            projection = p
            oldProjection?.stop()
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projection !== p) return
                    projection = null
                    stopVideo("MediaProjection was revoked by Android or the user.")
                    CaptureDiagnostics.info("ProjectionService", "MediaProjection stopped by the system or user")
                    DiagnosticsSession.event("media_projection_stopped", mapOf("reason" to "system_or_user"))
                    onCaptureEnded?.invoke("MediaProjection ended. Restart capture if required.")
                    stopSelf()
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: RuntimeException) {
            CaptureDiagnostics.error("ProjectionService", "Could not start playback capture", e)
            onCaptureEnded?.invoke("Could not start internal audio capture. Try Internal audio again.")
            stopSelf()
            return START_NOT_STICKY
        }
        val ready = onProjection
        onProjection = null
        if (ready != null) ready() else stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (service === this) service = null
        stopVideo("Projection service stopped.")
        val active = projection
        projection = null
        CaptureDiagnostics.info("ProjectionService", "Foreground service destroyed; activeProjection=${active != null}")
        active?.stop()
        super.onDestroy()
    }

    private fun startVideo(file: File, onFailure: (String) -> Unit) {
        val activeProjection = projection
        if (activeProjection == null) {
            onFailure("Screen capture permission is unavailable.")
            return
        }
        if (videoRecording || !videoStarting.compareAndSet(false, true)) {
            onFailure("A screen recording is already starting.")
            return
        }
        videoExecutor.execute {
            try {
                file.parentFile?.mkdirs()
                val wm = getSystemService(WindowManager::class.java)
                val metrics = DisplayMetrics().also {
                    @Suppress("DEPRECATION")
                    wm.defaultDisplay.getRealMetrics(it)
                }
                val scale = minOf(1f, 1280f / maxOf(metrics.widthPixels, metrics.heightPixels))
                val width = (metrics.widthPixels * scale).toInt().coerceAtLeast(2) and -2
                val height = (metrics.heightPixels * scale).toInt().coerceAtLeast(2) and -2
                val recorder = MediaRecorder(this)
                videoRecorder = recorder
                recorder.apply {
                    setVideoSource(MediaRecorder.VideoSource.SURFACE)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                    setVideoSize(width, height)
                    setVideoFrameRate(30)
                    setVideoEncodingBitRate(5_000_000)
                    setMaxFileSize(512L * 1024 * 1024)
                    setOutputFile(file.absolutePath)
                    setOnInfoListener { _, what, _ ->
                        if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                            stopVideo("Video reached the 512 MB size limit.")
                        }
                    }
                    setOnErrorListener { _, what, extra ->
                        stopVideo("MediaRecorder failed (error=$what, extra=$extra).")
                    }
                    prepare()
                }
                val display = activeProjection.createVirtualDisplay(
                    "Lumen diagnostics",
                    width,
                    height,
                    metrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    recorder.surface,
                    null,
                    Handler(Looper.getMainLooper()),
                ) ?: error("Android did not create the screen capture display.")
                videoDisplay = display
                recorder.start()
                val recorderStartedNs = System.nanoTime()
                videoRecording = true
                DiagnosticsSession.videoStarted(width, height, 30, 5_000_000, recorderStartedNs)
                Handler(Looper.getMainLooper()).post { DiagnosticsSession.recording() }
            } catch (e: Exception) {
                videoDisplay?.release()
                videoDisplay = null
                runCatching { videoRecorder?.reset(); videoRecorder?.release() }
                videoRecorder = null
                val message = "Screen recording could not start: ${e.message ?: e.javaClass.simpleName}"
                Handler(Looper.getMainLooper()).post { onFailure(message) }
            } finally {
                videoStarting.set(false)
            }
        }
    }

    private fun stopVideo(reason: String? = null, onStopped: (() -> Unit)? = null) {
        if (!videoRecording && !videoStarting.get() && videoRecorder == null && videoDisplay == null) {
            onStopped?.let { Handler(Looper.getMainLooper()).post(it) }
            return
        }
        if (!stoppingVideo.compareAndSet(false, true)) {
            onStopped?.let { callback ->
                videoExecutor.execute { Handler(Looper.getMainLooper()).post(callback) }
            }
            return
        }
        videoExecutor.execute {
            val recorder = videoRecorder
            var failure = reason
            try {
                videoDisplay?.release()
                videoDisplay = null
                if (recorder != null) {
                    try {
                        recorder.stop()
                    } catch (e: RuntimeException) {
                        failure = "MediaRecorder could not finalize the MP4: ${e.message ?: e.javaClass.simpleName}"
                        CaptureDiagnostics.warn("DiagnosticsVideo", "Video recorder stopped without a complete MP4", e)
                    }
                    recorder.reset()
                    recorder.release()
                    videoRecorder = null
                }
                videoRecording = false
                DiagnosticsSession.videoStopped(failure)
            } finally {
                stoppingVideo.set(false)
                onStopped?.let { Handler(Looper.getMainLooper()).post(it) }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun readData(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
        else intent.getParcelableExtra("data")
}
