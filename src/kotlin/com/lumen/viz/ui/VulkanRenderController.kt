package com.lumen.viz.ui

import android.content.Context
import android.content.res.AssetManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the dedicated Vulkan rendering thread, Choreographer frame pacing,
 * native renderer handle lifetime, and surface lifecycle coordination.
 *
 * Threading guarantees:
 * - All four `VulkanNative` calls (`create`, `resize`, `render`, `destroy`)
 *   execute exclusively on [renderThread].
 * - `Choreographer` is obtained on [renderThread] so frame callbacks run
 *   serialized with lifecycle operations and never touch the Android main thread.
 * - [onSurfaceDestroyed] and [release] synchronously drain teardown on the
 *   render thread (bounded by [TEARDOWN_TIMEOUT_MS]) before returning, ensuring
 *   native resources are destroyed before Android releases the underlying
 *   [Surface].
 * - A strong reference to [AssetManager] is held for the entire lifetime of any
 *   nonzero native handle, satisfying `AAssetManager*` lifetime requirements.
 */
class VulkanRenderController(
    context: Context,
    initialPreset: VulkanPreset = VulkanPreset.NEBULA_TUNNEL,
    val audioBridge: VulkanAudioBridge = VulkanAudioBridge(),
    private val onStateChanged: ((VulkanRenderState) -> Unit)? = null,
) {
    // Hold application-scoped AssetManager to avoid leaking an Activity Context.
    private val appAssets: AssetManager = context.applicationContext.assets
    private val stateMachine = VulkanLifecycleStateMachine(initialPreset)
    private val released = AtomicBoolean(false)

    private val threadLock = Any()
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    // Render-thread-only fields:
    private var choreographer: Choreographer? = null
    private var nativeHandle: Long = 0L
    private var activeSurface: Surface? = null
    private var retainedAssets: AssetManager? = null
    private var scheduledGeneration: Long = 0L

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        onDoFrame(scheduledGeneration, frameTimeNanos)
    }

    @Volatile
    var currentState: VulkanRenderState = VulkanRenderState.Idle
        private set

    fun start() {
        if (released.get()) return
        ensureThread()
    }

    fun onSurfaceCreated(surface: Surface) {
        if (released.get()) return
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
        handler.post {
            if (released.get()) return@post
            if (!surface.isValid) {
                emitState(
                    VulkanRenderState.Failed(
                        code = VulkanErrorCode.INVALID_SURFACE,
                        message = "Surface is invalid on creation",
                        preset = stateMachine.preset,
                    ),
                )
                return@post
            }

            // Tear down any previous handle before binding the new surface.
            cancelFrameCallbackOnThread()
            destroyNativeOnThread()

            activeSurface = surface
            stateMachine.onSurfaceCreated()
            initializeNativeOnThread()
            scheduleNextFrameOnThread()
        }
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        if (released.get()) return
        val handler = ensureThread() ?: return
        val safeW = width.coerceAtLeast(0)
        val safeH = height.coerceAtLeast(0)
        handler.post {
            if (released.get()) return@post
            val changed = stateMachine.onSurfaceSizeChanged(safeW, safeH)
            if (nativeHandle != 0L && changed) {
                try {
                    VulkanNative.resize(nativeHandle, safeW, safeH)
                } catch (t: Throwable) {
                    handleNativeErrorOnThread(
                        code = VulkanErrorCode.VULKAN_INIT_FAILED,
                        message = "Native resize failed: ${t.message}",
                        cause = t,
                    )
                    return@post
                }
            }

            if (safeW == 0 || safeH == 0) {
                cancelFrameCallbackOnThread()
                if (nativeHandle != 0L) {
                    emitState(VulkanRenderState.Paused(stateMachine.preset))
                }
            } else if (stateMachine.shouldScheduleFrames) {
                emitState(VulkanRenderState.Rendering(stateMachine.preset))
                scheduleNextFrameOnThread()
            } else if (nativeHandle == 0L && stateMachine.canInitializeNative) {
                initializeNativeOnThread()
                scheduleNextFrameOnThread()
            }
        }
    }

    /**
     * Synchronously stops frame callbacks and destroys the native renderer
     * before returning so Android does not release the underlying [Surface]
     * while Vulkan is still using it.
     */
    fun onSurfaceDestroyed() {
        runOnRenderThreadSync {
            cancelFrameCallbackOnThread()
            destroyNativeOnThread()
            activeSurface = null
            stateMachine.onSurfaceDestroyed()
            if (!released.get()) {
                emitState(VulkanRenderState.Idle)
            }
        }
    }

    fun onPause() {
        val handler = synchronized(threadLock) { renderHandler } ?: return
        handler.post {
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
        if (released.get()) return
        val handler = ensureThread() ?: return
        handler.post {
            if (released.get()) return@post
            if (stateMachine.onResume()) {
                audioBridge.resume()
            }
            if (nativeHandle == 0L && stateMachine.canInitializeNative) {
                initializeNativeOnThread()
            }
            if (stateMachine.shouldScheduleFrames) {
                emitState(VulkanRenderState.Rendering(stateMachine.preset))
                scheduleNextFrameOnThread()
            }
        }
    }

    fun setPreset(preset: VulkanPreset) {
        if (released.get()) return
        val handler = ensureThread() ?: return
        handler.post {
            if (released.get()) return@post
            if (!stateMachine.onPresetChanged(preset)) {
                return@post
            }
            cancelFrameCallbackOnThread()
            destroyNativeOnThread()
            if (stateMachine.canInitializeNative && activeSurface?.isValid == true) {
                initializeNativeOnThread()
                if (nativeHandle != 0L && stateMachine.hasValidSize) {
                    try {
                        VulkanNative.resize(nativeHandle, stateMachine.width, stateMachine.height)
                    } catch (t: Throwable) {
                        handleNativeErrorOnThread(
                            code = VulkanErrorCode.VULKAN_INIT_FAILED,
                            message = "Native resize after preset switch failed: ${t.message}",
                            cause = t,
                        )
                        return@post
                    }
                }
                scheduleNextFrameOnThread()
            }
        }
    }

    /**
     * Permanently stops the controller, destroys native resources synchronously,
     * and terminates the rendering thread. Safe to call repeatedly.
     */
    fun release() {
        if (!released.compareAndSet(false, true)) return

        val threadToStop: HandlerThread?
        runOnRenderThreadSync {
            cancelFrameCallbackOnThread()
            destroyNativeOnThread()
            activeSurface = null
            audioBridge.pause()
            stateMachine.onRelease()
            choreographer = null
            emitState(VulkanRenderState.Idle)
        }

        synchronized(threadLock) {
            threadToStop = renderThread
            renderHandler = null
            renderThread = null
        }

        threadToStop?.quitSafely()
        if (threadToStop != null && Thread.currentThread() !== threadToStop) {
            try {
                threadToStop.join(TEARDOWN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun ensureThread(): Handler? {
        synchronized(threadLock) {
            if (released.get()) return null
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

    private fun runOnRenderThreadSync(action: () -> Unit) {
        val thread: HandlerThread?
        val handler: Handler?
        synchronized(threadLock) {
            thread = renderThread
            handler = renderHandler
        }
        if (thread == null || handler == null || !thread.isAlive) {
            return
        }
        if (Thread.currentThread() === thread) {
            action()
            return
        }
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                action()
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            try {
                val completed = latch.await(TEARDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                if (!completed) {
                    Log.w(TAG, "Timed out waiting for render thread teardown after ${TEARDOWN_TIMEOUT_MS}ms")
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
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
        if (stateMachine.hasValidSize) {
            try {
                VulkanNative.resize(handle, stateMachine.width, stateMachine.height)
            } catch (t: Throwable) {
                handleNativeErrorOnThread(
                    code = VulkanErrorCode.VULKAN_INIT_FAILED,
                    message = "Initial Vulkan resize failed: ${t.message}",
                    cause = t,
                )
                return
            }
        }

        if (stateMachine.shouldScheduleFrames) {
            emitState(VulkanRenderState.Rendering(preset))
        } else {
            emitState(VulkanRenderState.Paused(preset))
        }
    }

    private fun destroyNativeOnThread() {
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
        chor.postFrameCallback(frameCallback)
    }

    private fun cancelFrameCallbackOnThread() {
        choreographer?.removeFrameCallback(frameCallback)
        stateMachine.clearFrameSchedule()
    }

    private fun onDoFrame(callbackGeneration: Long, frameTimeNanos: Long) {
        val timestamp = if (frameTimeNanos > 0L) frameTimeNanos else SystemClock.elapsedRealtimeNanos()
        if (!stateMachine.onFrameCallbackFired(callbackGeneration, timestamp)) {
            if (stateMachine.shouldScheduleFrames) {
                scheduleNextFrameOnThread()
            }
            return
        }

        val handle = nativeHandle
        if (handle == 0L || activeSurface?.isValid != true) {
            stateMachine.onNativeFailure()
            return
        }

        val audioFrame = audioBridge.consumeForFrame()
        try {
            VulkanNative.render(
                handle = handle,
                monoPcm = audioFrame.pcm,
                bands = VulkanAudioBridge.EMPTY_BANDS,
                spectrum = VulkanAudioBridge.EMPTY_SPECTRUM,
                intensity = audioFrame.intensity,
                sampleRateHz = audioFrame.sampleRateHz,
                frameTimeNanos = timestamp,
            )
        } catch (t: Throwable) {
            handleNativeErrorOnThread(
                code = VulkanErrorCode.RENDER_THREAD_FAILURE,
                message = "Native render failed: ${t.message}",
                cause = t,
            )
            return
        }

        scheduleNextFrameOnThread()
    }

    private fun handleNativeErrorOnThread(
        code: VulkanErrorCode,
        message: String,
        cause: Throwable? = null,
    ) {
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
        currentState = state
        onStateChanged?.invoke(state)
    }

    companion object {
        private const val TAG = "VulkanRenderController"
        private const val RENDER_THREAD_NAME = "LumenVulkanRender"
        private const val TEARDOWN_TIMEOUT_MS = 2_000L
    }
}
