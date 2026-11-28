package com.lumen.viz.audio

import android.util.Log
import java.util.ArrayDeque

internal object CaptureDiagnostics {
    private const val MAX_EVENTS = 2000
    private val sessionStartedMs = System.currentTimeMillis()
    private val events = ArrayDeque<String>()

    fun info(tag: String, message: String) = record(Log.INFO, tag, message, null)

    fun warn(tag: String, message: String, error: Throwable? = null) =
        record(Log.WARN, tag, message, error)

    fun error(tag: String, message: String, error: Throwable? = null) =
        record(Log.ERROR, tag, message, error)

    @Synchronized
    fun export(): String = buildString {
        appendLine("Lumen capture diagnostics")
        appendLine("sessionStartedEpochMs=$sessionStartedMs")
        appendLine("exportedEpochMs=${System.currentTimeMillis()}")
        appendLine("entries=${events.size}")
        appendLine()
        events.forEach { appendLine(it) }
    }

    @Synchronized
    private fun record(level: Int, tag: String, message: String, error: Throwable?) {
        val timestamp = System.currentTimeMillis()
        val line = buildString {
            append(timestamp)
            append(' ')
            append(tag)
            append(": ")
            append(message)
            error?.let {
                append(" [")
                append(it.javaClass.simpleName)
                append(": ")
                append(it.message)
                append(']')
                val stackTrace = Log.getStackTraceString(it).take(4000)
                if (stackTrace.isNotBlank()) {
                    append('\n')
                    append(stackTrace)
                }
            }
        }
        if (events.size == MAX_EVENTS) events.removeFirst()
        events.addLast(line)
        when (level) {
            Log.ERROR -> Log.e(tag, message, error)
            Log.WARN -> Log.w(tag, message, error)
            else -> Log.i(tag, message)
        }
    }
}
