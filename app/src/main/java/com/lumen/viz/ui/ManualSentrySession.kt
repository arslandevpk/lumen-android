package com.lumen.viz.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.sentry.ITransaction
import io.sentry.Sentry

// Owned by the foreground visualizer. All calls run on the main thread.
internal class ManualSentrySession {
    var replay by mutableStateOf(false)
        private set
    var tracing by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var interval: ITransaction? = null

    fun setReplayEnabled(enabled: Boolean) {
        if (enabled == replay) return
        error = null
        runCatching {
            if (enabled) {
                check(Sentry.isEnabled())
                Sentry.replay().start()
            } else Sentry.replay().stop()
            replay = enabled
        }.onFailure { error = "Could not change Sentry replay." }
    }

    fun setTracingEnabled(enabled: Boolean) {
        if (enabled == tracing) return
        if (enabled && !Sentry.isEnabled()) {
            error = "Sentry unavailable."
            return
        }
        tracing = enabled
        if (!enabled) {
            com.lumen.viz.diagnostics.PresetMetrics.current?.let { annotate(it.snapshot()) }
            finishInterval()
        }
    }

    fun annotate(values: Map<String, String>) {
        val trace = interval ?: return
        runCatching { values.forEach { (key, value) -> trace.setData(key, value) } }
            .onFailure { error = "Could not attach metrics." }
    }

    fun finishInterval() {
        val previous = interval
        interval = null
        runCatching { previous?.finish() }.onFailure { error = "Could not finish trace." }
    }

    // One transaction per selection interval. No callbacks on audio or render threads.
    fun selection(preset: String, source: String) {
        if (!tracing) return
        finishInterval()
        runCatching {
            interval = Sentry.startTransaction("Lumen visualizer", "lumen.manual").apply {
                setTag("preset", preset)
                setTag("audio.source", source)
            }
        }.onFailure {
            tracing = false
            error = "Could not start trace."
        }
    }

    fun stop() {
        setReplayEnabled(false)
        setTracingEnabled(false)
    }
}
