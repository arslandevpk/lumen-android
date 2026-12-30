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
import android.util.DisplayMetrics
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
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
import com.lumen.viz.diagnostics.LumenCapture
import com.lumen.viz.diagnostics.DiagnosticsSession
import com.lumen.viz.diagnostics.DiagnosticsState
import com.lumen.viz.model.AudioSource
import com.lumen.viz.ui.HdrGlow
import com.lumen.viz.ui.VisualizerScreen
import java.io.File
import java.io.IOException

private val AmoledColors = darkColorScheme(
    background = Color.Black,
    primary = Color(0xFF78E9CA),
    onPrimary = Color(0xFF06261F),
    secondary = Color(0xFF78E9CA),
    secondaryContainer = Color(0xFF184337),
    onSecondaryContainer = Color(0xFFABF6DF),
    surface = Color(0xFF101216),
    surfaceVariant = Color(0xFF171A1F),
    surfaceDim = Color.Black,
    surfaceBright = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF101216),
    surfaceContainer = Color(0xFF171A1F),
    surfaceContainerHigh = Color(0xFF1D2127),
    surfaceContainerHighest = Color(0xFF252931),
    surfaceTint = Color.Black,
    onBackground = Color.White,
    onSurface = Color.White,
    onSurfaceVariant = Color(0xFFB7BFC9),
)

class MainActivity : ComponentActivity() {

    private lateinit var engine: AudioEngine
    private var error by mutableStateOf<String?>(null)
    private var selected by mutableStateOf(AudioSource.DEMO)
    private var fileName by mutableStateOf<String?>(null)
    private var fileUri: Uri? = null
    private var fullscreen by mutableStateOf(false)
    private var fftSize by mutableStateOf(1024)
    private var hdrEnabled by mutableStateOf(false)
    private var hdrAvailable by mutableStateOf(false)
    private var hdrWideGamut by mutableStateOf(false)
    private var hdrGlow by mutableStateOf(HdrGlow.OFF)
    private var pending: AudioSource? = null
    private var pendingProjectionAction: (() -> Unit)? = null
    private var captureCallbackPending = false
    private var lastExport: File? = null
    private val healthHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val reportSeek = Runnable { LumenCapture.event("file_seek") }
    private val deviceSample = object : Runnable {
        override fun run() {
            runCatching {
                val power = getSystemService(android.os.PowerManager::class.java)
                val thermal = power?.currentThermalStatus ?: -1
                val heap = Runtime.getRuntime()
                LumenCapture.event("device_health", mapOf(
                    "thermal_status" to thermal,
                    "power_save" to (power?.isPowerSaveMode == true).toString(),
                    "heap_mb" to ((heap.totalMemory() - heap.freeMemory()) / 1048576).toInt(),
                    "heap_limit_mb" to (heap.maxMemory() / 1048576).toInt(),
                    "native_heap_mb" to (android.os.Debug.getNativeHeapAllocatedSize() / 1048576).toInt(),
                    "refresh_hz" to (display?.refreshRate?.toInt() ?: 0)
                ), warning = thermal >= android.os.PowerManager.THERMAL_STATUS_SEVERE)
            }
            healthHandler.postDelayed(this, 30000L)
        }
    }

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
        DiagnosticsSession.event("permission_result", mapOf(
            "permission" to Manifest.permission.RECORD_AUDIO,
            "source" to (src?.name ?: "unknown"),
            "granted" to granted.toString(),
        ))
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
        if (uri != null) openAudioFile(uri, persist = true)
    }

    private val trackPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        DiagnosticsSession.event("permission_result", mapOf("source" to "FILE", "granted" to allowed.toString()))
        if (allowed) showTracks() else filePicker.launch(arrayOf("audio/*"))
    }

    private fun chooseTrack() {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
            else Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) showTracks()
        else if (getPreferences(MODE_PRIVATE).getBoolean("trackAsked", false) &&
            !shouldShowRequestPermissionRationale(permission)) filePicker.launch(arrayOf("audio/*"))
        else {
            getPreferences(MODE_PRIVATE).edit().putBoolean("trackAsked", true).apply()
            trackPermission.launch(permission)
        }
    }

    private fun showTracks() {
        val media = android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        kotlin.concurrent.thread(name = "LumenTracks") {
            val tracks = runCatching {
                contentResolver.query(media, arrayOf("_id", "_display_name"), "is_music != 0", null,
                    "_display_name COLLATE NOCASE ASC")?.use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            val name = cursor.getString(1) ?: continue
                            if (PickerTypes.track(name)) add(name to
                                android.content.ContentUris.withAppendedId(media, cursor.getLong(0)))
                        }
                    }
                }
            }.getOrNull().orEmpty()
            runOnUiThread {
                if (isDestroyed || isFinishing || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return@runOnUiThread
                if (tracks.isEmpty()) filePicker.launch(arrayOf("audio/*"))
                else android.app.AlertDialog.Builder(this).setTitle("Tracks")
                    .setItems(tracks.map { it.first }.toTypedArray()) { _, i ->
                        openAudioFile(tracks[i].second)
                    }
                    .setNeutralButton("Browse files") { _, _ -> filePicker.launch(arrayOf("audio/*")) }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    internal fun openAudioFile(uri: Uri, persist: Boolean = false) {
        val name = runCatching {
            if (uri.scheme == "file") uri.lastPathSegment else displayName(uri)
        }.getOrNull().orEmpty()
        if (!PickerTypes.track(name)) {
            Toast.makeText(this, "Choose an audio file such as MP3, WAV, FLAC or M4A", Toast.LENGTH_SHORT).show()
            return
        }
        if (persist) runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        LumenCapture.event("audio_file_selected")
        stopInternalCapture()
        fileUri = uri
        fileName = name
        selected = AudioSource.FILE
        error = engine.start(AudioSource.FILE, uri)
        DiagnosticsSession.event("audio_source_applied", mapOf(
            "source" to selected.name,
            "result" to (error ?: "success"),
            "fileName" to "withheld_for_privacy",
        ))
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
        DiagnosticsSession.event("media_projection_consent_result", mapOf(
            "granted" to (res.resultCode == RESULT_OK && data != null).toString(),
            "captureIntent" to "default_display",
        ))
        if (res.resultCode == RESULT_OK && data != null) {
            if (!captureCallbackPending && pendingProjectionAction == null) return@registerForActivityResult
            ProjectionService.onProjection = {
                if (DiagnosticsSession.status.value.state == DiagnosticsState.PERMISSION_PENDING &&
                    captureCallbackPending
                ) {
                    captureCallbackPending = false
                    startDiagnosticsVideo()
                }
                pendingProjectionAction?.invoke()
                pendingProjectionAction = null
            }
            ProjectionService.onCaptureEnded = { message ->
                if (selected == AudioSource.INTERNAL) resetInternalCapture(message)
                else {
                    DiagnosticsSession.videoStopped(message)
                    if (message != null) error = message
                }
            }
            try {
                ProjectionService.start(this, res.resultCode, data)
            } catch (e: RuntimeException) {
                CaptureDiagnostics.error("InternalCapture", "Could not start projection service", e)
                if (captureCallbackPending) {
                    captureCallbackPending = false
                    DiagnosticsSession.videoStopped("Could not start screen capture service.")
                    DiagnosticsSession.recording()
                    error = "Could not start screen recording."
                } else {
                    resetInternalCapture("Could not start internal audio capture. Try Internal audio again.")
                }
            }
        } else {
            val action = pendingProjectionAction
            pendingProjectionAction = null
            if (captureCallbackPending) {
                captureCallbackPending = false
                DiagnosticsSession.videoStopped("Screen capture permission was denied.")
                DiagnosticsSession.recording()
            } else if (action != null) {
                error = "Screen capture permission was denied."
                selected = AudioSource.DEMO
                engine.goIdle()
            }
        }
    }

    private val saveDiagnosticsPicker = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-7z-compressed")
    ) { uri ->
        val source = lastExport
        if (uri == null) return@registerForActivityResult
        if (source == null || !source.isFile) {
            error = "The session ZIP is no longer available."
            return@registerForActivityResult
        }
        Thread({
            try {
                contentResolver.openOutputStream(uri)?.use { output ->
                    source.inputStream().use { input -> input.copyTo(output) }
                } ?: throw IOException("Could not open the selected destination")
                LumenCapture.event("diagnostics_saved")
                runOnUiThread { Toast.makeText(this, "Diagnostics archive saved", Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) {
                LumenCapture.event("diagnostics_save_failed", failure = true)
                runOnUiThread { error = "Could not save diagnostics ZIP: ${e.message ?: e.javaClass.simpleName}" }
            }
        }, "lumen-diagnostics-save").start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val preferences = getPreferences(MODE_PRIVATE)
        hdrEnabled = preferences.getBoolean("visualizer_hdr", false)
        hdrGlow = HdrGlow.entries.firstOrNull { it.name == preferences.getString("hdr_glow", null) } ?: HdrGlow.OFF
        applyHdrDisplay()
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
                    onPlayPause = {
                        engine.togglePlay()
                        DiagnosticsSession.event("file_playback_toggled", mapOf("playing" to engine.isPlaying().toString()))
                    },
                    onSeek = {
                        engine.seekRatio(it)
                        healthHandler.removeCallbacks(reportSeek)
                        healthHandler.postDelayed(reportSeek, 500L)
                        DiagnosticsSession.event("file_playback_seek_requested", mapOf("ratio" to it.toString()))
                    },
                    onFullscreen = ::toggleFullscreen,
                    onDisplayRate = ::pickDisplayMode,
                    hdrEnabled = hdrEnabled && hdrAvailable,
                    hdrAvailable = hdrAvailable,
                    hdrWideGamut = hdrWideGamut,
                    hdrGlow = hdrGlow,
                    onHdrGlow = { glow ->
                        hdrGlow = glow
                        getPreferences(MODE_PRIVATE).edit().putString("hdr_glow", glow.name).apply()
                        DiagnosticsSession.event("hdr_glow_changed", mapOf("strength" to glow.name))
                    },
                    onHdrToggle = {
                        hdrEnabled = !hdrEnabled
                        getPreferences(MODE_PRIVATE).edit().putBoolean("visualizer_hdr", hdrEnabled).apply()
                        applyHdrDisplay()
                    },
                    onExportCaptureDiagnostics = ::exportCaptureDiagnostics,
                    onFftSize = { n ->
                        fftSize = n
                        engine.setFftSize(n)
                        DiagnosticsSession.event("fft_size_applied", mapOf(
                            "requested" to n.toString(),
                            "configured" to engine.fftSize.toString(),
                            "effective" to "observed_per_analysis_frame",
                        ))
                    },
                    onDiagnosticsToggle = ::toggleDiagnostics,
                    onShareDiagnostics = ::shareDiagnostics,
                    onSaveDiagnostics = {
                        lastExport = DiagnosticsSession.status.value.export
                        lastExport?.let { saveDiagnosticsPicker.launch(it.name) }
                    },
                )
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        LumenCapture.event("low_memory", warning = true)
    }

    override fun onResume() {
        super.onResume()
        healthHandler.removeCallbacks(deviceSample)
        healthHandler.post(deviceSample)
        applyHdrDisplay()
        applyFullscreen()
        DiagnosticsSession.event("app_resumed")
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
        val recording = isFinishing && DiagnosticsSession.status.value.state in setOf(
                DiagnosticsState.RECORDING, DiagnosticsState.PERMISSION_PENDING,
            )
        if (recording) {
            ProjectionService.stopDiagnosticsRecording("Activity finished.") {
                DiagnosticsSession.stop()
                stopInternalCapture(force = true)
            }
        } else stopInternalCapture(force = true)
        super.onDestroy()
    }

    override fun onStop() {
        DiagnosticsSession.event("app_backgrounded", mapOf("videoContinues" to "true"))
        healthHandler.removeCallbacksAndMessages(null)
        super.onStop()
    }

    private fun stopInternalCapture(force: Boolean = false) {
        if (!force && DiagnosticsSession.status.value.state in setOf(
                DiagnosticsState.PERMISSION_PENDING, DiagnosticsState.RECORDING,
            )
        ) return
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
        DiagnosticsSession.event("audio_source_applied", mapOf(
            "source" to AudioSource.DEMO.name,
            "result" to "reset_after_capture_failure_or_end",
        ))
    }

    private fun exportCaptureDiagnostics() {
        if (!BuildConfig.DEBUG) return
        CaptureDiagnostics.info(
            "InternalCapture",
            "Diagnostics export requested; source=$selected; fftSize=$fftSize",
        )
        captureDiagnosticsPicker.launch("lumen-capture-diagnostics-${System.currentTimeMillis()}.txt")
    }

    private fun toggleDiagnostics(
        enabled: Boolean,
        initialState: Map<String, String>,
        includeCapturedAudio: Boolean,
    ) {
        LumenCapture.event("recording_requested", mapOf("enabled" to enabled.toString(), "include_audio" to includeCapturedAudio.toString()))
        if (enabled) {
            if (!DiagnosticsSession.start(this, initialState + mapOf(
                "hdrRequested" to (hdrEnabled && hdrAvailable).toString(),
                "hdrGlow" to hdrGlow.name,
                "hdrWindowApi" to "android.view.Window.setColorMode",
                "hdrWindowColorMode" to hdrWindowColorModeName(),
                "windowBrightnessOverride" to window.attributes.screenBrightness.toString(),
            ), includeCapturedAudio)) {
                error = DiagnosticsSession.status.value.message
                return
            }
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            DiagnosticsSession.recordDeviceState(metrics, selected.name, fftSize)
            DiagnosticsSession.event("screen_capture_scope", mapOf(
                "scope" to "full_display",
                "disclosure" to "Android MediaProjection consent is required; recording may include content outside Lumen while backgrounded.",
            ))
            if (ProjectionService.projection != null) {
                startDiagnosticsVideo()
            } else {
                captureCallbackPending = true
                DiagnosticsSession.permissionPending()
                launchProjectionConsent()
            }
        } else {
            captureCallbackPending = false
            pendingProjectionAction = null
            if (ProjectionService.projection == null) DiagnosticsSession.stop()
            else ProjectionService.stopDiagnosticsRecording("user_stopped") {
                DiagnosticsSession.stop()
                if (selected != AudioSource.INTERNAL) stopInternalCapture(force = true)
            }
        }
    }

    private fun launchProjectionConsent() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val consent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        projectionLauncher.launch(consent)
    }

    private fun startDiagnosticsVideo() {
        val file = DiagnosticsSession.videoFile() ?: return
        ProjectionService.startDiagnosticsRecording(file) { message ->
            DiagnosticsSession.videoStopped(message)
            DiagnosticsSession.recording()
            error = message
        }
    }

    private fun shareDiagnostics() {
        val file = DiagnosticsSession.status.value.export
        if (file == null || !file.isFile) {
            error = "The session ZIP is no longer available."
            return
        }
        lastExport = file
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/x-7z-compressed")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        LumenCapture.event("diagnostics_share_requested")
        startActivity(Intent.createChooser(send, "Share diagnostics session"))
    }

    /** Pick the requested refresh rate at the current panel resolution. */
    private fun pickDisplayMode(refreshRate: Float, useVeloRefreshPolicy: Boolean) {
        val d = display ?: return
        val best = DisplayModePolicy.select(d.supportedModes, d.mode, refreshRate, useVeloRefreshPolicy) ?: return
        window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
        DiagnosticsSession.event("display_mode_requested", mapOf(
            "requestedHz" to refreshRate.toString(),
            "configuredModeId" to best.modeId.toString(),
            "configuredModeHz" to best.refreshRate.toString(),
            "activeModeIdObserved" to d.mode.modeId.toString(),
            "activeRefreshRateObservedHz" to d.refreshRate.toString(),
            "measurement" to "Display API; request may not be honored",
        ))
    }

    private fun hdrWindowColorModeName(): String =
        if (window.colorMode == android.content.pm.ActivityInfo.COLOR_MODE_HDR) "COLOR_MODE_HDR" else "COLOR_MODE_DEFAULT"

    private fun applyHdrDisplay() {
        val screen = display
        hdrAvailable = screen?.isHdr == true
        hdrWideGamut = screen?.preferredWideGamutColorSpace ==
            android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.DISPLAY_P3)
        val useHdr = hdrEnabled && hdrAvailable
        window.colorMode = if (useHdr && android.os.Build.VERSION.SDK_INT >= 33) android.content.pm.ActivityInfo.COLOR_MODE_HDR else
            android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT
        val attributes = window.attributes
        attributes.screenBrightness = if (useHdr) 1f else
            android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = attributes
        if (android.os.Build.VERSION.SDK_INT >= 35) window.setDesiredHdrHeadroom(if (useHdr) 0f else 1f)
        DiagnosticsSession.event("hdr_display_requested", mapOf(
            "enabled" to useHdr.toString(),
            "api" to "android.view.Window.setColorMode",
            "windowColorMode" to hdrWindowColorModeName(),
            "windowBrightnessOverride" to window.attributes.screenBrightness.toString(),
            "headroomApi" to if (Build.VERSION.SDK_INT >= 35) "android.view.Window.setDesiredHdrHeadroom" else "unavailable",
            "desiredHeadroomRequest" to if (Build.VERSION.SDK_INT >= 35) {
                if (useHdr) "system_default" else "1.0"
            } else "unavailable",
            "glow" to hdrGlow.name,
            "displayHdrTypes" to (screen?.hdrCapabilities?.supportedHdrTypes ?: intArrayOf()).joinToString(","),
            "preferredWideGamut" to (screen?.preferredWideGamutColorSpace?.name ?: "unavailable"),
        ))
    }

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun choose(src: AudioSource) {
        if (src == selected && src != AudioSource.DEMO) {
            engine.goIdle()
            if (src == AudioSource.INTERNAL) stopInternalCapture()
            DiagnosticsSession.event("audio_source_applied", mapOf("source" to AudioSource.DEMO.name, "result" to "idle"))
            selected = AudioSource.DEMO
            fileName = null
            error = null
            return
        }
        DiagnosticsSession.event("audio_source_requested", mapOf("source" to src.name))
        val needsMic = src == AudioSource.MIC || src == AudioSource.INTERNAL
        if (needsMic && !hasMic()) {
            pending = src
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        when (src) {
            AudioSource.FILE -> chooseTrack()
            AudioSource.INTERNAL -> {
                CaptureDiagnostics.info("InternalCapture", "Internal audio capture requested")
                val startInternal = {
                    selected = AudioSource.INTERNAL
                    fileName = null
                    error = engine.start(AudioSource.INTERNAL)
                    DiagnosticsSession.event("audio_source_applied", mapOf(
                        "source" to selected.name,
                        "result" to (error ?: "success"),
                    ))
                    if (error != null) resetInternalCapture(error)
                }
                if (ProjectionService.projection != null) startInternal()
                else {
                    pendingProjectionAction = startInternal
                    launchProjectionConsent()
                }
            }
            else -> {
                stopInternalCapture()
                selected = src
                fileName = null
                error = engine.start(src)
                DiagnosticsSession.event("audio_source_applied", mapOf(
                    "source" to src.name,
                    "result" to (error ?: "success"),
                ))
            }
        }
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        DiagnosticsSession.event("fullscreen_changed", mapOf("fullscreen" to fullscreen.toString()))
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
