package com.lumen.viz

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.lumen.viz.audio.AudioEngine
import com.lumen.viz.audio.CaptureDiagnostics
import com.lumen.viz.audio.ProjectionService
import com.lumen.viz.model.AudioSource
import com.lumen.viz.ui.VisualizerScreen
import java.io.IOException

private val AmoledColors = darkColorScheme(
    background = Color.Black,
    surface = Color.Black,
    surfaceVariant = Color.Black,
    surfaceDim = Color.Black,
    surfaceBright = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color.Black,
    surfaceContainer = Color.Black,
    surfaceContainerHigh = Color.Black,
    surfaceContainerHighest = Color.Black,
    surfaceTint = Color.Black,
    onBackground = Color.White,
    onSurface = Color.White,
    onSurfaceVariant = Color.White,
)

class MainActivity : ComponentActivity() {

    private lateinit var engine: AudioEngine
    private var error by mutableStateOf<String?>(null)
    private var selected by mutableStateOf(AudioSource.DEMO)
    private var fileName by mutableStateOf<String?>(null)
    private var fileUri: Uri? = null
    private var fullscreen by mutableStateOf(false)
    private var fftSize by mutableStateOf(1024)
    private var pending: AudioSource? = null

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val src = pending
        pending = null
        if (src == AudioSource.INTERNAL) {
            CaptureDiagnostics.info(
                "InternalCapture",
                "RECORD_AUDIO permission ${if (granted) "granted" else "denied"}",
            )
        }
        if (granted && src != null) {
            choose(src)
        } else {
            error = "Microphone permission was denied."
            selected = AudioSource.DEMO
            engine.goIdle()
        }
    }

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            openAudioFile(uri)
        }
    }

    internal fun openAudioFile(uri: Uri) {
        stopInternalCapture()
        fileUri = uri
        fileName = if (uri.scheme == "file") uri.lastPathSegment ?: "Track" else displayName(uri)
        selected = AudioSource.FILE
        error = engine.start(AudioSource.FILE, uri)
    }

    private val captureDiagnosticsPicker = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri == null) {
            CaptureDiagnostics.info("InternalCapture", "Diagnostics export cancelled in document picker")
        } else {
            try {
                val output = contentResolver.openOutputStream(uri)
                    ?: throw IOException("Could not open the selected document")
                output.bufferedWriter(Charsets.UTF_8).use {
                    it.write(CaptureDiagnostics.export())
                }
                Toast.makeText(this, "Capture diagnostics exported", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                CaptureDiagnostics.error("InternalCapture", "Could not export capture diagnostics", e)
                error = "Could not export capture diagnostics: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        CaptureDiagnostics.info(
            "InternalCapture",
            "MediaProjection consent ${if (res.resultCode == RESULT_OK && data != null) "granted" else "denied"}",
        )
        if (res.resultCode == RESULT_OK && data != null) {
            ProjectionService.onProjection = {
                selected = AudioSource.INTERNAL
                fileName = null
                error = engine.start(AudioSource.INTERNAL)
                if (error != null) resetInternalCapture(error)
            }
            ProjectionService.onCaptureEnded = ::resetInternalCapture
            try {
                ProjectionService.start(this, res.resultCode, data)
            } catch (e: RuntimeException) {
                CaptureDiagnostics.error("InternalCapture", "Could not start projection service", e)
                resetInternalCapture("Could not start internal audio capture. Try Internal audio again.")
            }
        } else {
            error = "Screen capture permission was denied."
            selected = AudioSource.DEMO
            engine.goIdle()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pickDisplayMode(90f, useVeloRefreshPolicy = false)
        engine = AudioEngine(applicationContext)
        engine.onStatus = { msg -> runOnUiThread { error = msg } }
        savedInstanceState?.let {
            selected = runCatching { AudioSource.valueOf(it.getString("sel") ?: "") }
                .getOrDefault(AudioSource.DEMO)
            if (selected == AudioSource.INTERNAL) selected = AudioSource.DEMO
            fileName = it.getString("fname")
            fileUri = it.getString("uri")?.let { s -> Uri.parse(s) }
            fullscreen = it.getBoolean("fs")
            fftSize = it.getInt("fft", 1024)
        }
        engine.setFftSize(fftSize)
        setContent {
            MaterialTheme(colorScheme = AmoledColors) {
                VisualizerScreen(
                    engine = engine,
                    error = error,
                    selected = selected,
                    fileName = fileName,
                    fullscreen = fullscreen,
                    fftSize = fftSize,
                    onSource = ::choose,
                    onPlayPause = { engine.togglePlay() },
                    onSeek = { engine.seekRatio(it) },
                    onFullscreen = ::toggleFullscreen,
                    onDisplayRate = ::pickDisplayMode,
                    onExportCaptureDiagnostics = ::exportCaptureDiagnostics,
                    onFftSize = { n ->
                        fftSize = n
                        engine.setFftSize(n)
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyFullscreen()
        // Re-establish audio after the app was away, keeping the same source.
        if (!engine.isLive()) {
            when (selected) {
                AudioSource.MIC -> if (hasMic()) error = engine.start(AudioSource.MIC)
                AudioSource.FILE -> fileUri?.let { error = engine.start(AudioSource.FILE, it) }
                else -> Unit
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyFullscreen()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("sel", selected.name)
        outState.putString("fname", fileName)
        outState.putString("uri", fileUri?.toString())
        outState.putBoolean("fs", fullscreen)
        outState.putInt("fft", fftSize)
    }

    override fun onDestroy() {
        engine.stop()
        stopInternalCapture()
        super.onDestroy()
    }

    private fun stopInternalCapture() {
        ProjectionService.onProjection = null
        ProjectionService.onCaptureEnded = null
        stopService(Intent(this, ProjectionService::class.java))
    }

    private fun resetInternalCapture(message: String?) {
        engine.goIdle()
        stopInternalCapture()
        selected = AudioSource.DEMO
        fileName = null
        error = message
    }

    private fun exportCaptureDiagnostics() {
        if (!BuildConfig.DEBUG) return
        CaptureDiagnostics.info(
            "InternalCapture",
            "Diagnostics export requested; source=$selected; fftSize=$fftSize",
        )
        captureDiagnosticsPicker.launch("lumen-capture-diagnostics-${System.currentTimeMillis()}.txt")
    }

    /** Pick the requested refresh rate at the current panel resolution. */
    private fun pickDisplayMode(refreshRate: Float, useVeloRefreshPolicy: Boolean) {
        val d = display ?: return
        val best = DisplayModePolicy.select(d.supportedModes, d.mode, refreshRate, useVeloRefreshPolicy) ?: return
        window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
    }

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun choose(src: AudioSource) {
        if (src == selected && src != AudioSource.DEMO) {
            engine.goIdle()
            if (src == AudioSource.INTERNAL) stopInternalCapture()
            selected = AudioSource.DEMO
            fileName = null
            error = null
            return
        }
        val needsMic = src == AudioSource.MIC || src == AudioSource.INTERNAL
        if (needsMic && !hasMic()) {
            pending = src
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        when (src) {
            AudioSource.FILE -> filePicker.launch(arrayOf("audio/*"))
            AudioSource.INTERNAL -> {
                CaptureDiagnostics.info("InternalCapture", "Internal audio capture requested")
                val mpm = getSystemService(MediaProjectionManager::class.java)
                val consent = if (Build.VERSION.SDK_INT >= 34) {
                    mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                } else {
                    mpm.createScreenCaptureIntent()
                }
                CaptureDiagnostics.info(
                    "InternalCapture",
                    "Launching ${if (Build.VERSION.SDK_INT >= 34) "default-display" else "screen"} capture consent",
                )
                projectionLauncher.launch(consent)
            }
            else -> {
                stopInternalCapture()
                selected = src
                fileName = null
                error = engine.start(src)
            }
        }
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        applyFullscreen()
    }

    private fun applyFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, !fullscreen)
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.isAppearanceLightStatusBars = false
        c.isAppearanceLightNavigationBars = false
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) c.hide(WindowInsetsCompat.Type.systemBars())
        else c.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && idx >= 0) return cursor.getString(idx)
        }
        return uri.lastPathSegment ?: "Track"
    }
}
