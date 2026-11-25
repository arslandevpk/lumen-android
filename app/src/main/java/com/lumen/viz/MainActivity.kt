package com.lumen.viz

import android.Manifest
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.lumen.viz.audio.AudioEngine
import com.lumen.viz.audio.ProjectionService
import com.lumen.viz.model.AudioSource
import com.lumen.viz.ui.VisualizerScreen

class MainActivity : ComponentActivity() {

    private lateinit var engine: AudioEngine
    private var status by mutableStateOf<String?>(null)
    private var selected by mutableStateOf(AudioSource.DEMO)
    private var pending: AudioSource? = null

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val src = pending
        pending = null
        if (granted && src != null) choose(src) else status = "Microphone permission denied"
    }

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            selected = AudioSource.FILE
            status = engine.start(AudioSource.FILE, uri) ?: "Playing file"
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            ProjectionService.onProjection = {
                selected = AudioSource.INTERNAL
                status = engine.start(AudioSource.INTERNAL) ?: "Capturing internal audio"
            }
            ProjectionService.start(this, res.resultCode, data)
        } else {
            status = "Screen capture permission denied"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = AudioEngine(applicationContext)
        setContent {
            MaterialTheme {
                VisualizerScreen(
                    engine = engine,
                    status = status,
                    selected = selected,
                    onSource = ::choose,
                )
            }
        }
    }

    override fun onDestroy() {
        engine.stop()
        super.onDestroy()
    }

    private fun choose(src: AudioSource) {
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
                status = engine.start(src)
            }
        }
    }
}
