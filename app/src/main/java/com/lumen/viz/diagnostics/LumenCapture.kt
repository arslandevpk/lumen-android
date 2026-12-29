package com.lumen.viz.diagnostics

import android.app.Application
import android.util.Log
import com.lumen.viz.BuildConfig
import io.bitdrift.capture.Capture.Logger
import io.bitdrift.capture.Configuration
import io.bitdrift.capture.replay.SessionReplayConfiguration
import io.bitdrift.capture.providers.session.SessionStrategy

/** Only pass fixed labels and aggregate numbers. Never pass exception messages or user input. */
internal object LumenCapture {
    @Volatile private var started = false
    @Volatile private var preset = "unknown"
    @Volatile private var source = "DEMO"

    fun start(app: Application) {
        if (BuildConfig.BITDRIFT_SDK_KEY.isBlank()) return
        runCatching {
            Logger.start(
                apiKey = BuildConfig.BITDRIFT_SDK_KEY,
                sessionStrategy = SessionStrategy.Fixed(),
                initialFields = mapOf("lumen_build" to BuildConfig.GIT_SHA.take(12)),
                configuration = Configuration(sessionReplayConfiguration = SessionReplayConfiguration()),
                context = app,
            )
            started = Logger.sessionUrl != null
            event("lumen_start")
        }.onFailure { Log.w("LumenCapture", "Bitdrift initialization unavailable") }
    }

    fun sessionUrl(): String? = runCatching { Logger.sessionUrl }.getOrNull()

    fun selection(tag: String, audio: String, renderer: String) {
        preset = tag
        source = audio
        event("lumen_selection", mapOf("engine" to renderer))
    }

    fun event(name: String, fields: Map<String, String> = emptyMap(), warning: Boolean = false,
              failure: Boolean = false) {
        if (!started) return
        runCatching {
            val values = mapOf("preset" to preset, "source" to source) + fields
            when {
                failure -> Logger.logError(fields = values) { name }
                warning -> Logger.logWarning(fields = values) { name }
                else -> Logger.logInfo(fields = values) { name }
            }
        }
    }
}
