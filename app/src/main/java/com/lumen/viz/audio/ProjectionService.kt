package com.lumen.viz.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Foreground service required by Android 14+ before MediaProjection can be used.
 * Holds the projection for the AudioPlaybackCapture internal source.
 */
class ProjectionService : Service() {

    companion object {
        var projection: MediaProjection? = null
            private set
        var onProjection: (() -> Unit)? = null
        var onCaptureEnded: ((String?) -> Unit)? = null

        fun start(context: Context, resultCode: Int, data: Intent) {
            val i = Intent(context, ProjectionService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
            context.startForegroundService(i)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channelId = "capture"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, "Audio capture", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Lumen is capturing audio")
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
            val oldProjection = projection
            projection = p
            oldProjection?.stop()
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projection !== p) return
                    projection = null
                    CaptureDiagnostics.info("ProjectionService", "MediaProjection stopped by the system or user")
                    onCaptureEnded?.invoke("Internal audio capture ended. Tap Internal audio to restart.")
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
        val active = projection
        projection = null
        CaptureDiagnostics.info("ProjectionService", "Foreground service destroyed; activeProjection=${active != null}")
        active?.stop()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun readData(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
        else intent.getParcelableExtra("data")
}
