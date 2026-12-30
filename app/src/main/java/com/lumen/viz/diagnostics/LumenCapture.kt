package com.lumen.viz.diagnostics

import android.app.Application
import android.util.Log
import android.os.Looper
import android.os.Handler
import android.os.SystemClock
/* Disabled
import com.posthog.PostHog
import sh.measure.android.Measure
import sh.measure.android.attributes.AttributeValue
import sh.measure.android.attributes.IntAttr
import sh.measure.android.attributes.StringAttr
*/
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

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var screen = "startup"
    @Volatile private var engine = "unknown"
    private val born = SystemClock.elapsedRealtime()

    @Volatile var captureStatus = "SDK key missing"
        private set

    fun start(app: Application) {
        if (BuildConfig.BITDRIFT_SDK_KEY.isNotBlank()) initBitdrift(app)
        event("lumen_start", mapOf("android_api" to android.os.Build.VERSION.SDK_INT))
    }

    private fun initBitdrift(app: Application) {
        runCatching {
            Logger.start(
                apiKey = BuildConfig.BITDRIFT_SDK_KEY,
                sessionStrategy = SessionStrategy.Fixed(),
                initialFields = mapOf("lumen_build" to BuildConfig.GIT_SHA.take(12)),
                configuration = Configuration(sessionReplayConfiguration = SessionReplayConfiguration()),
                context = app,
            )
            // Successful SDK startup is independent of session URL availability.
            started = true
            captureStatus = "SDK started · Automatic capture"
        }.onFailure {
            captureStatus = "SDK initialization failed · " + it.javaClass.simpleName
            Log.w("LumenCapture", captureStatus)
        }
    }

    fun isBitdriftStarted(): Boolean = started

    fun sessionUrl(): String? = runCatching { Logger.sessionUrl }.getOrNull()

    fun selection(tag: String, audio: String, renderer: String) {
        engine = renderer
        preset = tag
        source = audio
        event("lumen_selection", mapOf("engine" to renderer))
    }

    fun screenChanged(value: String) {
        if (screen == value) return
        val previous = screen
        screen = value
        event("screen_viewed", mapOf("previous_screen" to previous))
    }

    // The local archive may include paths and detailed logs. Only mirror selected fields.
    fun fromLocalEvent(name: String, f: Map<String, String>) {
        when (name) {
            "app_resumed", "app_backgrounded" -> event(name)
            "permission_result", "media_projection_consent_result" ->
                event(name, mapOf("granted" to (f["granted"] == "true").toString(),
                    "requested_source" to (f["source"] ?: "projection")), warning = f["granted"] != "true")
            "audio_source_requested", "audio_source_applied" -> {
                val input = f["source"] ?: "unknown"
                val reset = f["result"] == "reset_after_capture_failure_or_end"
                val failed = !reset && f["result"] !in listOf(null, "idle", "success")
                event(name, mapOf("source" to input, "status" to when {
                    name.endsWith("requested") -> "requested"
                    reset -> "reset"
                    failed -> "failed"
                    else -> "applied"
                }), failure = failed)
            }
            "audio_read_error" -> event(name, mapOf("read_code" to (f["readResult"]?.toIntOrNull() ?: 0),
                "source" to (f["source"] ?: source)), failure = true)
            "renderer_error" -> event(name, mapOf("backend" to "opengl"), failure = true)
            "file_playback_toggled" -> event(name, mapOf("playing" to (f["playing"] == "true").toString()))
            "hdr_glow_changed" -> event(name, mapOf("strength" to f["strength"].orEmpty()))
            "fft_size_applied" -> event(name, mapOf("configured_fft" to (f["configured"]?.toIntOrNull() ?: 0)))
            "display_mode_requested" -> event(name, mapOf(
                "requested_hz" to f["requestedHz"].orEmpty(),
                "observed_hz" to f["activeRefreshRateObservedHz"].orEmpty()))
        }
    }

    fun event(name: String, fields: Map<String, Any> = emptyMap(), warning: Boolean = false,
              failure: Boolean = false) {
        val values = mapOf<String, Any>(
            "preset" to preset, "source" to source, "engine" to engine, "screen" to screen,
            "lumen_build" to BuildConfig.GIT_SHA.take(12),
            "uptime_s" to ((SystemClock.elapsedRealtime() - born) / 1000).toInt(),
            "severity" to if (failure) "error" else if (warning) "warning" else "info"
        ) + fields
        // Persist only the active capture. Prefix prevents re-entering fromLocalEvent.
        val session = DiagnosticsSession.activeSessionId()
        main.post {
            val safe = values.mapValues { it.value.toString() }
            if (session != null && session == DiagnosticsSession.activeSessionId()) {
                runCatching { DiagnosticsSession.event("metric_" + name, safe) }
            }
            runCatching { LumenTelemetry.observe(name, safe, failure) }
                .onFailure { Log.w("LumenCapture", "Sentry dispatch failed") }
            /* Disabled
            runCatching { PostHog.capture(name, properties = values) }
                .onFailure { Log.w("LumenCapture", "PostHog dispatch failed") }
            runCatching {
                val attrs = mutableMapOf<String, AttributeValue>()
                values.forEach { (key, value) ->
                    attrs[key] = if (value is Int) IntAttr(value) else StringAttr(value.toString())
                }
                Measure.trackEvent(name, attrs)
            }.onFailure { Log.w("LumenCapture", "Measure dispatch failed") }
            */
            if (started) runCatching {
                val tags = safe
                when {
                    failure -> Logger.logError(fields = tags) { name }
                    warning -> Logger.logWarning(fields = tags) { name }
                    else -> Logger.logInfo(fields = tags) { name }
                }
            }.onFailure { Log.w("LumenCapture", "Bitdrift dispatch failed") }
        }
    }
}
