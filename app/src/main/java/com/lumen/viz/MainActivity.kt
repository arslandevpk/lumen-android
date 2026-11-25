package com.lumen.viz

import android.Manifest
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.lumen.viz.audio.AudioEngine
import com.lumen.viz.audio.ProjectionService
import com.lumen.viz.model.AudioSource
import com.lumen.viz.ui.VisualizerScreen

class MainActivity : ComponentActivity() {

    private lateinit var engine: AudioEngine
    private var error by mutableStateOf<String?>(null)
    private var selected by mutableStateOf(AudioSource.DEMO)
    private var fileName by mutableStateOf<String?>(null)
    private var fullscreen by mutableStateOf(false)
    private var pending: AudioSource? = null

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val src = pending
        pending = null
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
            fileName = displayName(uri)
            selected = AudioSource.FILE
            error = engine.start(AudioSource.FILE, uri)
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            ProjectionService.onProjection = {
                selected = AudioSource.INTERNAL
                fileName = null
                error = engine.start(AudioSource.INTERNAL)
            }
            ProjectionService.start(this, res.resultCode, data)
        } else {
            error = "Screen capture permission was denied."
            selected = AudioSource.DEMO
            engine.goIdle()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        engine = AudioEngine(applicationContext)
        setContent {
            MaterialTheme {
                VisualizerScreen(
                    engine = engine,
                    error = error,
                    selected = selected,
                    fileName = fileName,
                    fullscreen = fullscreen,
                    onSource = ::choose,
                    onPlayPause = { engine.togglePlay() },
                    onSeek = { engine.seekRatio(it) },
                    onFullscreen = ::toggleFullscreen,
                )
            }
        }
    }

    override fun onDestroy() {
        engine.stop()
        super.onDestroy()
    }

    private fun choose(src: AudioSource) {
        if (src == selected && src != AudioSource.DEMO) {
            engine.goIdle()
            selected = AudioSource.DEMO
            fileName = null
            error = null
            return
        }
        val needsMic = src == AudioSource.MIC || src == AudioSource.INTERNAL
        if (needsMic && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pending = src
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        when (src) {
            AudioSource.FILE -> filePicker.launch(arrayOf("audio/*"))
            AudioSource.INTERNAL -> {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            }
            else -> {
                selected = src
                fileName = null
                error = engine.start(src)
            }
        }
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        val c = WindowInsetsControllerCompat(window, window.decorView)
        if (fullscreen) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && idx >= 0) return cursor.getString(idx)
        }
        return uri.lastPathSegment ?: "Track"
    }
}
