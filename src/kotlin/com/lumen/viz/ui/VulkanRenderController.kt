package com.lumen.viz.ui

import androidx.compose.ui.graphics.toArgb

import android.content.Context
import android.content.res.AssetManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Outcome of a synchronous teardown request executed on the render thread.
 */
enum class VulkanTeardownResult {
    /** Native resources were destroyed on the owning render thread. */
    COMPLETED,

    /** No live render thread existed when teardown was requested. */
    NO_THREAD,

    /** The render thread rejected the teardown task (e.g. shutting down). */
    POST_REJECTED,

    /** Calling thread was interrupted while waiting for render-thread teardown. */
    INTERRUPTED,

    /**
     * Render thread did not complete teardown within the bounded wait.
     * Callers must NOT assume the native renderer has finished touching the
     * Surface (native blocking Vulkan calls such as `vkWaitForFences` cannot
     * be preempted from Kotlin).
     */
    TIMED_OUT,
}

/**
 * Owns the dedicated Vulkan rendering thread, Choreographer frame pacing,
 * native renderer handle lifetime, and surface lifecycle coordination.
 *
 * Threading guarantees:
 * - All four `VulkanNative` calls (`create`, `resize`, `render`, `destroy`)
 *   execute exclusively on [renderThread].
 * - `Choreographer` is obtained on [renderThread] so frame callbacks run
 *   serialized with lifecycle operations and never touch the Android main thread.
 * - An atomic [teardownEpoch] is incremented **immediately on the caller thread**
 *   when teardown begins so no queued frame callback or pending lifecycle task
 *   can start new native work while teardown is waiting to run.
 * - [onSurfaceDestroyed] and [release] never hold [threadLock] while waiting
 *   and return an explicit [VulkanTeardownResult]. Timeouts are never reported
 *   as successful teardown.
 * - A strong reference to [AssetManager] is held for the entire lifetime of any
 *   nonzero native handle, satisfying `AAssetManager*` lifetime requirements.
 * - State callbacks are dispatched asynchronously to the Android main looper
 *   with exception isolation so render threads never block on UI listeners.
 */
class VulkanRenderController(
    context: Context,
    initialPreset: VulkanPreset = VulkanPreset.NEBULA_TUNNEL,
    val audioBridge: VulkanAudioBridge = VulkanAudioBridge(),
    private val onStateChanged: ((VulkanRenderState) -> Unit)? = null,
) {
    // Hold application-scoped AssetManager to avoid leaking an Activity Context.
    private val appAssets: AssetManager = context.applicationContext.assets
    private val mainHandler: Handler? = Looper.getMainLooper()?.let { Handler(it) }
    private val health = VulkanHealth()
    private var localDrawCount = 0L
    private val stateMachine = VulkanLifecycleStateMachine(initialPreset)
    private val released = AtomicBoolean(false)
    private val teardownTimedOut = AtomicBoolean(false)

    // Bumped immediately on the caller thread when surface teardown or release
    // starts, preventing any queued render/create/resize task from executing.
    private val teardownEpoch = AtomicLong(0L)

    // Latest-value coalesced requests (avoids unbounded queue growth under rapid events).
    private val latestPresetLock = Any()
    private var pendingPreset: VulkanPreset? = null
    private val resizeLock = Any()
    private var pendingResizeWidth: Int = -1
    private var pendingResizeHeight: Int = -1
    private var resizeTaskPosted: Boolean = false
    private var presetTaskPosted: Boolean = false

    private val threadLock = Any()
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    // Render-thread-only fields:
    private var choreographer: Choreographer? = null
    private var nativeHandle: Long = 0L
    private var activeSurface: Surface? = null
    private var retainedAssets: AssetManager? = null
    private var scheduledGeneration: Long = 0L
    private var scheduledEpoch: Long = 0L

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        onDoFrame(scheduledGeneration, scheduledEpoch, frameTimeNanos)
    }

    @Volatile
    var currentState: VulkanRenderState = VulkanRenderState.Idle
        private set

    fun start() {
        if (released.get() || teardownTimedOut.get()) return
        ensureThread()
    }

    fun onSurfaceCreated(surface: Surface) {
        if (released.get() || teardownTimedOut.get()) return
        val handler = ensureThread() ?: run {
            emitState(
                VulkanRenderState.Failed(
                    code = VulkanErrorCode.RENDER_THREAD_FAILURE,
                    message = "Failed to start Vulkan render thread",
                    preset = stateMachine.preset,
                ),
            )
            return
        }
        val expectedEpoch = teardownEpoch.get()
        postOrLog(handler) {
            if (released.get() || teardownTimedOut.get() || expectedEpoch != teardownEpoch.get()) {
                return@postOrLog
            }
            if (!surface.isValid) {
                emitState(
                    VulkanRenderState.Failed(
                        code = VulkanErrorCode.INVALID_SURFACE,
                        message = "Surface is invalid on creation",
                        preset = stateMachine.preset,
                    ),
                )
                return@postOrLog
            }

            cancelFrameCallbackOnThread()
            destroyNativeOnThread()

            activeSurface = surface
            stateMachine.onSurfaceCreated()
            if (stateMachine.canInitializeNative) {
                initializeNativeOnThread()
                scheduleNextFrameOnThread()
            } else if (!stateMachine.isEffectivelyActive) {
                emitState(VulkanRenderState.Paused(stateMachine.preset))
            }
        }
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        if (released.get() || teardownTimedOut.get()) return
        val handler = ensureThread() ?: return
        val safeW = width.coerceAtLeast(0)
        val safeH = height.coerceAtLeast(0)
        val expectedEpoch = teardownEpoch.get()
        val shouldPost = synchronized(resizeLock) {
            pendingResizeWidth = safeW
            pendingResizeHeight = safeH
            if (resizeTaskPosted) {
                false
            } else {
                resizeTaskPosted = true
                true
            }
        }
        if (!shouldPost) return

        val posted = postOrLog(handler) {
            val w: Int
            val h: Int
            synchronized(resizeLock) {
                w = pendingResizeWidth
                h = pendingResizeHeight
                resizeTaskPosted = false
            }
            if (released.get() || teardownTimedOut.get() || expectedEpoch != teardownEpoch.get()) {
                return@postOrLog
            }
            applySurfaceSizeOnThread(w, h)
        }
        if (!posted) {
            synchronized(resizeLock) {
                resizeTaskPosted = false
            }
        }
    }

    /**
     * Immediately blocks new frame submissions via [teardownEpoch], cancels
     * pending callbacks, and waits up to [TEARDOWN_TIMEOUT_MS] for the render
     * thread to destroy native resources before Android releases the [Surface].
     */
    fun onSurfaceDestroyed(): VulkanTeardownResult {
        val myEpoch = teardownEpoch.incrementAndGet()
        val result = runOnRenderThreadSync {
            cancelFrameCallbackOnThread()
            destroyNativeOnThread()
            activeSurface = null
            stateMachine.onSurfaceDestroyed()
            if (!released.get()) {
                emitState(VulkanRenderState.Idle)
            }
        }
        handleTeardownResult(result, context = "surface destruction", epoch = myEpoch)
        return result
    }

    fun onPause() {
        val handler = synchronized(threadLock) { renderHandler } ?: return
        postOrLog(handler) {
            if (stateMachine.onPause()) {
                audioBridge.pause()
                cancelFrameCallbackOnThread()
                if (!released.get() && nativeHandle != 0L) {
                    emitState(VulkanRenderState.Paused(stateMachine.preset))
                }
            }
        }
    }

    fun onResume() {
        if (released.get() || teardownTimedOut.get()) return
        val handler = ensureThread() ?: return
        val expectedEpoch = teardownEpoch.get()
        postOrLog(handler) {
            if (released.get() || teardownTimedOut.get()) {
                return@postOrLog
            }
            if (stateMachine.onResume()) {
                syncAudioPauseStateOnThread()
            }
            if (expectedEpoch != teardownEpoch.get()) return@postOrLog
            if (nativeHandle == 0L && stateMachine.canInitializeNative) {
                initializeNativeOnThread()
            }
            if (stateMachine.shouldScheduleFrames) {
                if (!applyResizeIfNeededOnThread()) return@postOrLog
                emitState(VulkanRenderState.Rendering(stateMachine.preset))
                scheduleNextFrameOnThread()
            }
        }
    }

    fun setActivityResumed(resumed: Boolean) {
        if (resumed) onResume() else onPause()
    }

    fun setWindowVisible(visible: Boolean) {
        if (released.get() || teardownTimedOut.get()) return
        val handler = ensureThread() ?: return
        val expectedEpoch = teardownEpoch.get()
        postOrLog(handler) {
            if (released.get() || teardownTimedOut.get()) return@postOrLog
            if (!stateMachine.setWindowVisible(visible)) return@postOrLog
            syncAudioPauseStateOnThread()
            if (!stateMachine.isEffectivelyActive) {
                cancelFrameCallbackOnThread()
                if (nativeHandle != 0L) {
                    emitState(VulkanRenderState.Paused(stateMachine.preset))
                }
                return@postOrLog
            }
            if (expectedEpoch != teardownEpoch.get()) return@postOrLog
            if (nativeHandle == 0L && stateMachine.canInitializeNative) {
                initializeNativeOnThread()
            }
            if (stateMachine.shouldScheduleFrames) {
                if (!applyResizeIfNeededOnThread()) return@postOrLog
                emitState(VulkanRenderState.Rendering(stateMachine.preset))
                scheduleNextFrameOnThread()
            }
        }
    }

    fun setPreset(preset: VulkanPreset) {
        if (released.get() || teardownTimedOut.get()) return
        val handler = ensureThread() ?: return
        val expectedEpoch = teardownEpoch.get()
        val shouldPost = synchronized(latestPresetLock) {
            pendingPreset = preset
            if (presetTaskPosted) {
                false
            } else {
                presetTaskPosted = true
                true
            }
        }
        if (!shouldPost) return

        val posted = postOrLog(handler) {
            val targetPreset: VulkanPreset?
            synchronized(latestPresetLock) {
                targetPreset = pendingPreset
                pendingPreset = null
                presetTaskPosted = false
            }
            if (targetPreset == null ||
                released.get() ||
                teardownTimedOut.get()
            ) {
                return@postOrLog
            }
            if (!stateMachine.onPresetChanged(targetPreset)) {
                return@postOrLog
            }
            cancelFrameCallbackOnThread()
            destroyNativeOnThread()
            if (expectedEpoch != teardownEpoch.get()) return@postOrLog
            if (stateMachine.canInitializeNative && activeSurface?.isValid == true) {
                initializeNativeOnThread()
                scheduleNextFrameOnThread()
            }
        }
        if (!posted) {
            synchronized(latestPresetLock) {
                presetTaskPosted = false
            }
        }
    }

    /**
     * Permanently stops the controller, destroys native resources synchronously,
     * and terminates the rendering thread. Safe to call repeatedly.
     */
    fun release(): VulkanTeardownResult {
        if (!released.compareAndSet(false, true)) {
            return if (teardownTimedOut.get()) {
                VulkanTeardownResult.TIMED_OUT
            } else {
                VulkanTeardownResult.COMPLETED
            }
        }

        val myEpoch = teardownEpoch.incrementAndGet()
        val result = runOnRenderThreadSync {
            cancelFrameCallbackOnThread()
            destroyNativeOnThread()
            activeSurface = null
            audioBridge.pause()
            stateMachine.onRelease()
            choreographer = null
            emitState(VulkanRenderState.Idle)
        }
        handleTeardownResult(result, context = "controller release", epoch = myEpoch)

        val threadToStop: HandlerThread?
        synchronized(threadLock) {
            threadToStop = renderThread
            renderHandler = null
            renderThread = null
        }

        // Only quit/join cleanly if teardown did not time out inside native code.
        if (result != VulkanTeardownResult.TIMED_OUT && threadToStop != null) {
            threadToStop.quitSafely()
            if (Thread.currentThread() !== threadToStop) {
                try {
                    threadToStop.join(TEARDOWN_TIMEOUT_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        } else if (threadToStop != null) {
            threadToStop.quitSafely()
        }
        return result
    }

    private fun handleTeardownResult(
        result: VulkanTeardownResult,
        context: String,
        epoch: Long,
    ) {
        when (result) {
            VulkanTeardownResult.COMPLETED,
            VulkanTeardownResult.NO_THREAD,
            -> Unit

            VulkanTeardownResult.TIMED_OUT -> {
                teardownTimedOut.set(true)
                val msg = "Timed out after ${TEARDOWN_TIMEOUT_MS}ms waiting for $context (epoch=$epoch); native renderer may still be accessing the surface"
                Log.e(TAG, msg)
                emitState(
                    VulkanRenderState.Failed(
                        code = VulkanErrorCode.RENDER_THREAD_FAILURE,
                        message = msg,
                        preset = stateMachine.preset,
                    ),
                )
            }

            VulkanTeardownResult.POST_REJECTED -> {
                val msg = "Render thread rejected $context task (epoch=$epoch)"
                Log.e(TAG, msg)
                emitState(
                    VulkanRenderState.Failed(
                        code = VulkanErrorCode.RENDER_THREAD_FAILURE,
                        message = msg,
                        preset = stateMachine.preset,
                    ),
                )
            }

            VulkanTeardownResult.INTERRUPTED -> {
                val msg = "Interrupted while waiting for $context (epoch=$epoch)"
                Log.w(TAG, msg)
            }
        }
    }

    private fun ensureThread(): Handler? {
        synchronized(threadLock) {
            if (released.get() || teardownTimedOut.get()) return null
            renderHandler?.let { return it }

            val thread = HandlerThread(RENDER_THREAD_NAME, Process.THREAD_PRIORITY_DISPLAY)
            return try {
                thread.start()
                val looper = thread.looper
                if (looper == null) {
                    thread.quitSafely()
                    return null
                }
                val handler = Handler(looper)
                renderThread = thread
                renderHandler = handler
                handler
            } catch (t: Throwable) {
                Log.e(TAG, "Unable to start render thread", t)
                null
            }
        }
    }

    private fun postOrLog(handler: Handler, action: () -> Unit): Boolean {
        val posted = try {
            handler.post(action)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to post task to render thread", t)
            false
        }
        return posted
    }

    private fun runOnRenderThreadSync(action: () -> Unit): VulkanTeardownResult {
        val thread: HandlerThread?
        val handler: Handler?
        synchronized(threadLock) {
            thread = renderThread
            handler = renderHandler
        }
        if (thread == null || handler == null || !thread.isAlive) {
            return VulkanTeardownResult.NO_THREAD
        }
        if (Thread.currentThread() === thread) {
            action()
            return VulkanTeardownResult.COMPLETED
        }
        val latch = CountDownLatch(1)
        val posted = postOrLog(handler) {
            try {
                action()
            } finally {
                latch.countDown()
            }
        }
        if (!posted) {
            return VulkanTeardownResult.POST_REJECTED
        }
        return try {
            if (latch.await(TEARDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                VulkanTeardownResult.COMPLETED
            } else {
                VulkanTeardownResult.TIMED_OUT
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            VulkanTeardownResult.INTERRUPTED
        }
    }

    private fun applySurfaceSizeOnThread(safeW: Int, safeH: Int) {
        stateMachine.onSurfaceSizeChanged(safeW, safeH)
        if (safeW == 0 || safeH == 0) {
            cancelFrameCallbackOnThread()
            if (nativeHandle != 0L) {
                emitState(VulkanRenderState.Paused(stateMachine.preset))
            }
            return
        }
        if (nativeHandle == 0L && stateMachine.canInitializeNative) {
            initializeNativeOnThread()
            scheduleNextFrameOnThread()
            return
        }
        if (nativeHandle != 0L && stateMachine.needsNativeResize()) {
            if (!applyResizeIfNeededOnThread()) {
                return
            }
        }
        if (stateMachine.shouldScheduleFrames) {
            emitState(VulkanRenderState.Rendering(stateMachine.preset))
            scheduleNextFrameOnThread()
        }
    }

    private fun applyResizeIfNeededOnThread(): Boolean {
        val handle = nativeHandle
        if (handle == 0L || !stateMachine.needsNativeResize()) return true
        val w = stateMachine.width
        val h = stateMachine.height
        return try {
            VulkanNative.resize(handle, w, h)
            stateMachine.markNativeSizeApplied(w, h)
            true
        } catch (t: Throwable) {
            handleNativeErrorOnThread(
                code = VulkanErrorCode.VULKAN_INIT_FAILED,
                message = "Native resize failed: ${t.message}",
                cause = t,
            )
            false
        }
    }

    private fun initializeNativeOnThread() {
        val surface = activeSurface
        if (surface == null || !surface.isValid) {
            stateMachine.onNativeCreated(false)
            emitState(
                VulkanRenderState.Failed(
                    code = VulkanErrorCode.INVALID_SURFACE,
                    message = "Cannot initialize Vulkan: surface is null or invalid",
                    preset = stateMachine.preset,
                ),
            )
            return
        }

        if (!VulkanNative.ensureLoaded()) {
            stateMachine.onNativeCreated(false)
            val err = VulkanNative.loadError
            emitState(
                VulkanRenderState.Failed(
                    code = VulkanErrorCode.NATIVE_LIBRARY_LOAD_FAILED,
                    message = "Failed to load native library '${VulkanNative.LIBRARY_NAME}': ${err?.message}",
                    cause = err,
                    preset = stateMachine.preset,
                ),
            )
            return
        }

        val preset = stateMachine.preset
        emitState(VulkanRenderState.Initializing(preset))

        // Retain AssetManager strongly across the native handle lifetime.
        retainedAssets = appAssets
        val handle = try {
            VulkanNative.create(surface, appAssets, preset.nativeId)
        } catch (t: Throwable) {
            retainedAssets = null
            stateMachine.onNativeCreated(false)
            emitState(
                VulkanRenderState.Failed(
                    code = VulkanErrorCode.VULKAN_INIT_FAILED,
                    message = "VulkanNative.create threw for ${preset.nativeId}: ${t.message}",
                    cause = t,
                    preset = preset,
                ),
            )
            return
        }

        if (handle == 0L) {
            retainedAssets = null
            stateMachine.onNativeCreated(false)
            emitState(
                VulkanRenderState.Failed(
                    code = VulkanErrorCode.VULKAN_INIT_FAILED,
                    message = "Vulkan initialization returned 0 for preset ${preset.nativeId}",
                    preset = preset,
                ),
            )
            return
        }

        nativeHandle = handle
        stateMachine.onNativeCreated(true)
        if (!applyResizeIfNeededOnThread()) {
            return
        }

        if (stateMachine.shouldScheduleFrames) {
            emitState(VulkanRenderState.Rendering(preset))
        } else {
            emitState(VulkanRenderState.Paused(preset))
        }
    }

    private fun destroyNativeOnThread() {
        health.reset()
        val handle = nativeHandle
        if (handle != 0L) {
            nativeHandle = 0L
            try {
                VulkanNative.destroy(handle)
            } catch (t: Throwable) {
                Log.e(TAG, "Error destroying native Vulkan renderer", t)
            }
        }
        retainedAssets = null
        stateMachine.onNativeDestroyed()
    }

    private fun scheduleNextFrameOnThread() {
        if (released.get() || teardownTimedOut.get()) return
        if (!stateMachine.tryAcquireFrameSchedule()) return
        val chor = choreographer ?: try {
            Choreographer.getInstance().also { choreographer = it }
        } catch (t: Throwable) {
            stateMachine.clearFrameSchedule()
            handleNativeErrorOnThread(
                code = VulkanErrorCode.RENDER_THREAD_FAILURE,
                message = "Choreographer unavailable on render thread: ${t.message}",
                cause = t,
            )
            return
        }
        scheduledGeneration = stateMachine.surfaceGeneration
        scheduledEpoch = teardownEpoch.get()
        chor.postFrameCallback(frameCallback)
    }

    private fun cancelFrameCallbackOnThread() {
        choreographer?.removeFrameCallback(frameCallback)
        stateMachine.clearFrameSchedule()
    }

    private fun onDoFrame(
        callbackGeneration: Long,
        callbackEpoch: Long,
        frameTimeNanos: Long,
    ) {
        if (released.get() || teardownTimedOut.get() || callbackEpoch != teardownEpoch.get()) {
            stateMachine.clearFrameSchedule()
            return
        }
        val timestamp = if (frameTimeNanos > 0L) frameTimeNanos else SystemClock.elapsedRealtimeNanos()
        if (!stateMachine.onFrameCallbackFired(callbackGeneration, timestamp)) {
            if (stateMachine.shouldScheduleFrames && callbackEpoch == teardownEpoch.get()) {
                scheduleNextFrameOnThread()
            }
            return
        }

        val handle = nativeHandle
        if (handle == 0L || activeSurface?.isValid != true) {
            stateMachine.onNativeFailure()
            emitState(
                VulkanRenderState.Failed(
                    code = VulkanErrorCode.INVALID_SURFACE,
                    message = "Surface became invalid during rendering",
                    preset = stateMachine.preset,
                ),
            )
            return
        }

        val audioFrame = audioBridge.consumeForFrame(timestamp)
        if (released.get() || callbackEpoch != teardownEpoch.get()) return
        try {
            val mix = RenderMix.current
            VulkanNative.setMix(handle, mix?.stops?.first()?.toArgb() ?: 0, mix?.stops?.last()?.toArgb() ?: 0)
            val drawStart = System.nanoTime()
            VulkanNative.render(
                handle = handle,
                monoPcm = audioFrame.pcm,
                bands = VulkanAudioBridge.EMPTY_BANDS,
                spectrum = VulkanAudioBridge.EMPTY_SPECTRUM,
                intensity = audioFrame.intensity,
                sampleRateHz = audioFrame.sampleRateHz,
                frameTimeNanos = timestamp,
            )
            val drawEnd = System.nanoTime()
            val tag = stateMachine.preset.nativeId
            com.lumen.viz.diagnostics.PresetMetrics.draw("vulkan", tag, drawEnd)
            health.frame(stateMachine.preset, handle, timestamp, audioFrame)
            if (com.lumen.viz.diagnostics.DiagnosticsSession.isActive()) {
                com.lumen.viz.diagnostics.DiagnosticsSession.recordRender(
                    0L, tag, "vulkan", drawStart, drawEnd - drawStart, stateMachine.width,
                    stateMachine.height, audioFrame.intensity, ++localDrawCount)
                com.lumen.viz.diagnostics.DiagnosticsSession.recordRendererInput(mapOf(
                    "preset" to tag, "renderer" to "vulkan", "frameTimeNs" to timestamp.toString(),
                    "sampleRateHz" to audioFrame.sampleRateHz.toString(),
                    "realSamples" to audioFrame.realSampleCount.toString(),
                    "paddedSamples" to audioFrame.silenceSampleCount.toString(),
                    "droppedSamples" to audioFrame.droppedSamplesSinceLastFrame.toString()))
            }
        } catch (t: Throwable) {
            handleNativeErrorOnThread(
                code = VulkanErrorCode.RENDER_THREAD_FAILURE,
                message = "Native render failed: ${t.message}",
                cause = t,
            )
            return
        }

        if (callbackEpoch == teardownEpoch.get()) {
            scheduleNextFrameOnThread()
        }
    }

    private fun syncAudioPauseStateOnThread() {
        if (stateMachine.isEffectivelyActive) {
            audioBridge.resume()
        } else {
            audioBridge.pause()
        }
    }

    private fun handleNativeErrorOnThread(
        code: VulkanErrorCode,
        message: String,
        cause: Throwable? = null,
    ) {
        health.failure(stateMachine.preset, code)
        Log.e(TAG, message, cause)
        cancelFrameCallbackOnThread()
        destroyNativeOnThread()
        stateMachine.onNativeFailure()
        emitState(
            VulkanRenderState.Failed(
                code = code,
                message = message,
                cause = cause,
                preset = stateMachine.preset,
            ),
        )
    }

    private fun emitState(state: VulkanRenderState) {
        if (currentState == state) return
        currentState = state
        val listener = onStateChanged ?: return
        val deliver: () -> Unit = {
            try {
                listener.invoke(state)
            } catch (t: Throwable) {
                Log.e(TAG, "Unhandled exception in Vulkan render state listener", t)
            }
        }
        val handler = mainHandler
        if (handler != null) {
            handler.post(deliver)
        } else {
            deliver()
        }
    }

    companion object {
        private const val TAG = "VulkanRenderController"
        private const val RENDER_THREAD_NAME = "LumenVulkanRender"
        private const val TEARDOWN_TIMEOUT_MS = 2_000L
    }
}
