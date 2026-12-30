package com.lumen.viz.diagnostics

import android.content.Context
import android.os.Build
import android.os.PowerManager
import io.sentry.Breadcrumb
import io.sentry.Sentry
import io.sentry.SentryLevel
import io.sentry.android.core.SentryAndroid

internal object LumenTelemetry {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun enqueue(action: () -> Unit) {
        main.post { runCatching(action).onFailure { android.util.Log.w("Lumen", "Telemetry unavailable") } }
    }


    fun init(context: Context, dsn: String, isDebug: Boolean) {
        SentryAndroid.init(context) { options ->
            // Swap this URL anytime to migrate from Sentry Cloud -> GlitchTip
            options.dsn = dsn
            options.environment = if (isDebug) "debug" else "production"
            options.isSendDefaultPii = false            // Pure app-side, zero user PII

            // === Bitdrift-equivalent Android health ===
            options.isEnableAutoSessionTracking = false // No user analytics bloat
            options.isAnrEnabled = true                 // App Freezes (I1E4)
            options.anrTimeoutIntervalMillis = 3000
            options.isEnableNdk = true                  // C++ crashes: projectM / Oboe / GLES
            options.isEnableScopeSync = true            // Sync tags/breadcrumbs to NDK crashes
            options.isEnableAppStartProfiling = false
            options.isEnableFramesTracking = true       // Slow/frozen frames (aggregated)
            options.isEnableUserInteractionBreadcrumbs = false
            options.isEnableUserInteractionTracing = false
            options.isEnableActivityLifecycleBreadcrumbs = true
            options.isEnableNetworkEventBreadcrumbs = false

            // === 120 FPS / Free-tier protection ===
            options.setTracesSampler { context ->
                if (context.transactionContext.operation == "lumen.manual") 1.0 else 0.0
            }
            options.profilesSampleRate = 0.0
            options.isEnableAutoActivityLifecycleTracing = false
            options.isEnableSystemEventBreadcrumbs = false
            options.sessionReplay.sessionSampleRate = 0.0
            options.sessionReplay.onErrorSampleRate = 0.0
            options.maxBreadcrumbs = 40                 // Tiny ring buffer (like Bitdrift)

            // Attach thermal state (Android Thermal States 6ZfB) on every event
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            options.setBeforeSend { event, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
                    runCatching { event.setTag("thermal_status", powerManager.currentThermalStatus.toString()) }
                }
                event
            }
        }
    }

    // Call ONLY on discrete events — NEVER inside onDrawFrame() or the audio thread
    fun onPresetLoadFailed(presetTag: String, reason: String, gpuRenderer: String) {
        Sentry.withScope { scope ->
            scope.level = SentryLevel.ERROR
            scope.setTag("preset", presetTag)
            scope.setTag("renderer", "projectm-gles3")
            scope.setTag("gpu", gpuRenderer)
            scope.setExtra("projectm_error", reason)
            Sentry.captureMessage("MilkDrop preset load/shader failed: $presetTag", SentryLevel.ERROR)
        }
    }

    fun onAudioSourceChanged(source: String, sampleRateHz: Int, channels: Int, fftSize: Int) {
        Sentry.setTag("audio_source", source)
        Sentry.addBreadcrumb(Breadcrumb.info("audio_source_changed").apply {
            setData("source", source)
            setData("sample_rate_hz", sampleRateHz)
            setData("channels", channels)
            setData("fft_size", fftSize)
        })
    }

    // The shared capture bus only carries sanitized labels and aggregate counters.
    fun observe(name: String, fields: Map<String, String>, failure: Boolean) {
        if (!Sentry.isEnabled()) return
        if (name == "lumen_selection") {
            Sentry.configureScope { scope ->
                for (key in listOf("preset", "engine", "source")) fields[key]?.let { scope.setTag(key, it) }
            }
        }
        if (!failure && name != "session_summary" && name != "lumen_issue_marker") {
            Sentry.addBreadcrumb(Breadcrumb.info(name).apply {
                fields.forEach { (key, value) -> setData(key, value) }
            })
            return
        }
        Sentry.withScope { scope ->
            scope.setTag("event_type", name)
            fields.forEach { (key, value) ->
                if (key in listOf("preset", "source", "engine", "backend", "screen")) scope.setTag(key, value)
                else scope.setExtra(key, value)
            }
            Sentry.captureMessage("Lumen " + name, when {
                failure -> SentryLevel.ERROR
                name == "lumen_issue_marker" -> SentryLevel.WARNING
                else -> SentryLevel.INFO
            })
        }
    }

    // Extra projectM-only counters complement the shared summary.
    fun reportSessionSummary(
        presetTag: String,
        source: String,
        avgFps: Float,
        slowGaps: Long,
        pcmSubmissions: Long,
        avgSampleAgeMs: Float,
        clampedDeltas: Long,
        skippedDuplicates: Long,
        sensitivity: Float,
        avgIntensity: Float,
    ) {
        LumenCapture.event("projectm_detail", mapOf(
            "preset" to presetTag, "source" to source, "pcm_submissions" to pcmSubmissions,
            "clamped_deltas" to clampedDeltas, "skipped_duplicates" to skippedDuplicates,
        ))
        Sentry.withScope { scope ->
            scope.level = SentryLevel.INFO
            scope.setTag("event_type", "projectm_detail")
            scope.setTag("preset", presetTag)
            scope.setTag("audio_source", source)
            scope.setExtra("avg_fps", avgFps.toString())
            scope.setExtra("draw_gaps_over_50ms", slowGaps.toString())
            scope.setExtra("pcm_submissions", pcmSubmissions.toString())
            scope.setExtra("avg_sample_age_ms", avgSampleAgeMs.toString())
            scope.setExtra("clamped_deltas", clampedDeltas.toString())
            scope.setExtra("skipped_duplicates", skippedDuplicates.toString())
            scope.setExtra("sensitivity", sensitivity.toString())
            scope.setExtra("avg_intensity", avgIntensity.toString())
            Sentry.captureMessage("Preset session summary: $presetTag", SentryLevel.INFO)
        }
    }
}
