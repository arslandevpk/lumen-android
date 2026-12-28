package com.lumen.viz.ui

/**
 * Pure-Kotlin lifecycle and frame-scheduling state machine for the Vulkan
 * visualization subsystem.
 *
 * Kept free of Android framework types so lifecycle transitions, generation
 * gating, duplicate callback prevention, and preset switching rules can be
 * exercised in standalone JVM unit tests.
 *
 * Threading: callers must serialize access (in production, all mutations run
 * on the dedicated `LumenVulkanRender` thread).
 */
internal class VulkanLifecycleStateMachine(
    initialPreset: VulkanPreset = VulkanPreset.NEBULA_TUNNEL,
) {
    var preset: VulkanPreset = initialPreset
        private set

    var hasSurface: Boolean = false
        private set

    var width: Int = 0
        private set

    var height: Int = 0
        private set

    var isPaused: Boolean = false
        private set

    var isReleased: Boolean = false
        private set

    var hasNativeHandle: Boolean = false
        private set

    var hasFailed: Boolean = false
        private set

    var surfaceGeneration: Long = 0L
        private set

    var frameCallbackScheduled: Boolean = false
        private set

    var lastFrameTimeNanos: Long = 0L
        private set

    val hasValidSize: Boolean
        get() = width > 0 && height > 0

    val canInitializeNative: Boolean
        get() = !isReleased && hasSurface && !hasNativeHandle && !hasFailed

    val shouldScheduleFrames: Boolean
        get() = !isReleased && !isPaused && hasSurface && hasValidSize && hasNativeHandle && !hasFailed

    fun onSurfaceCreated(): Long {
        if (isReleased) return surfaceGeneration
        hasSurface = true
        hasFailed = false
        frameCallbackScheduled = false
        lastFrameTimeNanos = 0L
        return ++surfaceGeneration
    }

    fun onSurfaceSizeChanged(newWidth: Int, newHeight: Int): Boolean {
        if (isReleased) return false
        val w = newWidth.coerceAtLeast(0)
        val h = newHeight.coerceAtLeast(0)
        val changed = w != width || h != height
        width = w
        height = h
        return changed
    }

    fun onSurfaceDestroyed(): Long {
        hasSurface = false
        width = 0
        height = 0
        frameCallbackScheduled = false
        lastFrameTimeNanos = 0L
        hasFailed = false
        return ++surfaceGeneration
    }

    fun onNativeCreated(succeeded: Boolean) {
        if (isReleased) return
        hasNativeHandle = succeeded
        hasFailed = !succeeded
        if (!succeeded) {
            frameCallbackScheduled = false
        }
    }

    fun onNativeDestroyed() {
        hasNativeHandle = false
        frameCallbackScheduled = false
        lastFrameTimeNanos = 0L
    }

    fun onNativeFailure() {
        hasFailed = true
        frameCallbackScheduled = false
    }

    fun onPause(): Boolean {
        if (isPaused) return false
        isPaused = true
        frameCallbackScheduled = false
        return true
    }

    fun onResume(): Boolean {
        if (!isPaused || isReleased) return false
        isPaused = false
        lastFrameTimeNanos = 0L
        return true
    }

    /**
     * Switches to [newPreset]. Returns `true` if the preset actually changed
     * and the caller should recreate any existing native renderer handle.
     */
    fun onPresetChanged(newPreset: VulkanPreset): Boolean {
        if (isReleased || newPreset == preset) return false
        preset = newPreset
        hasFailed = false
        frameCallbackScheduled = false
        lastFrameTimeNanos = 0L
        surfaceGeneration++
        return true
    }

    fun onRelease(): Long {
        if (isReleased) return surfaceGeneration
        isReleased = true
        hasSurface = false
        width = 0
        height = 0
        isPaused = true
        frameCallbackScheduled = false
        hasFailed = false
        return ++surfaceGeneration
    }

    /**
     * Marks a frame callback as scheduled if rendering is active and no
     * callback is already in flight. Returns `true` when the caller should
     * actually post a new Choreographer callback.
     */
    fun tryAcquireFrameSchedule(): Boolean {
        if (!shouldScheduleFrames || frameCallbackScheduled) return false
        frameCallbackScheduled = true
        return true
    }

    /**
     * Called when a scheduled frame callback fires. Returns `true` only if the
     * callback belongs to the current [surfaceGeneration] and rendering is
     * still active.
     */
    fun onFrameCallbackFired(callbackGeneration: Long, frameTimeNanos: Long): Boolean {
        if (callbackGeneration != surfaceGeneration) {
            return false
        }
        frameCallbackScheduled = false
        if (!shouldScheduleFrames) {
            return false
        }
        if (frameTimeNanos <= 0L) {
            return false
        }
        if (lastFrameTimeNanos > 0L && frameTimeNanos <= lastFrameTimeNanos) {
            // Ignore duplicate or non-monotonic timestamps.
            return false
        }
        lastFrameTimeNanos = frameTimeNanos
        return true
    }

    fun clearFrameSchedule() {
        frameCallbackScheduled = false
    }
}
