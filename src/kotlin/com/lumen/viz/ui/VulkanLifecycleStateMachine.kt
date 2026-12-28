package com.lumen.viz.ui

/**
 * Pure-Kotlin lifecycle and frame-scheduling state machine for the Vulkan
 * visualization subsystem.
 *
 * Tracks activity lifecycle resume state and window visibility independently
 * so neither event can override the other. Also tracks the dimensions last
 * applied to the active native handle to eliminate redundant native resizes.
 *
 * Kept free of Android framework types so lifecycle transitions, visibility
 * gating, generation checks, duplicate callback prevention, and preset
 * switching rules can be exercised in standalone JVM unit tests.
 *
 * Threading: callers must serialize access (in production, all mutations run
 * on the dedicated `LumenVulkanRender` thread).
 */
internal class VulkanLifecycleStateMachine(
    initialPreset: VulkanPreset = VulkanPreset.NEBULA_TUNNEL,
    initialActivityResumed: Boolean = true,
    initialWindowVisible: Boolean = true,
) {
    var preset: VulkanPreset = initialPreset
        private set

    var hasSurface: Boolean = false
        private set

    var width: Int = 0
        private set

    var height: Int = 0
        private set

    var appliedNativeWidth: Int = -1
        private set

    var appliedNativeHeight: Int = -1
        private set

    var isActivityResumed: Boolean = initialActivityResumed
        private set

    var isWindowVisible: Boolean = initialWindowVisible
        private set

    /**
     * Backwards-compatible alias indicating the controller is paused due to
     * either activity pause or window invisibility.
     */
    val isPaused: Boolean
        get() = !isEffectivelyActive

    val isEffectivelyActive: Boolean
        get() = !isReleased && isActivityResumed && isWindowVisible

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
        get() = isEffectivelyActive && hasSurface && !hasNativeHandle && !hasFailed

    val shouldScheduleFrames: Boolean
        get() = isEffectivelyActive && hasSurface && hasValidSize && hasNativeHandle && !hasFailed

    fun needsNativeResize(): Boolean =
        hasNativeHandle && hasValidSize && (width != appliedNativeWidth || height != appliedNativeHeight)

    fun markNativeSizeApplied(appliedWidth: Int, appliedHeight: Int) {
        appliedNativeWidth = appliedWidth
        appliedNativeHeight = appliedHeight
    }

    fun onSurfaceCreated(): Long {
        if (isReleased) return surfaceGeneration
        hasSurface = true
        hasFailed = false
        frameCallbackScheduled = false
        lastFrameTimeNanos = 0L
        resetAppliedNativeSize()
        return ++surfaceGeneration
    }

    fun onSurfaceSizeChanged(newWidth: Int, newHeight: Int): Boolean {
        if (isReleased) return false
        val w = newWidth.coerceAtLeast(0)
        val h = newHeight.coerceAtLeast(0)
        val changed = w != width || h != height
        width = w
        height = h
        if (w == 0 || h == 0) {
            frameCallbackScheduled = false
        }
        return changed
    }

    fun onSurfaceDestroyed(): Long {
        hasSurface = false
        width = 0
        height = 0
        frameCallbackScheduled = false
        lastFrameTimeNanos = 0L
        hasFailed = false
        resetAppliedNativeSize()
        return ++surfaceGeneration
    }

    fun onNativeCreated(succeeded: Boolean) {
        if (isReleased) return
        hasNativeHandle = succeeded
        hasFailed = !succeeded
        resetAppliedNativeSize()
        if (!succeeded) {
            frameCallbackScheduled = false
        }
    }

    fun onNativeDestroyed() {
        hasNativeHandle = false
        frameCallbackScheduled = false
        lastFrameTimeNanos = 0L
        resetAppliedNativeSize()
    }

    fun onNativeFailure() {
        hasFailed = true
        frameCallbackScheduled = false
    }

    fun setActivityResumed(resumed: Boolean): Boolean {
        if (isReleased || isActivityResumed == resumed) return false
        isActivityResumed = resumed
        if (!isEffectivelyActive) {
            frameCallbackScheduled = false
        } else {
            lastFrameTimeNanos = 0L
        }
        return true
    }

    fun setWindowVisible(visible: Boolean): Boolean {
        if (isReleased || isWindowVisible == visible) return false
        isWindowVisible = visible
        if (!isEffectivelyActive) {
            frameCallbackScheduled = false
        } else {
            lastFrameTimeNanos = 0L
        }
        return true
    }

    fun onPause(): Boolean = setActivityResumed(false)

    fun onResume(): Boolean = setActivityResumed(true)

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
        resetAppliedNativeSize()
        surfaceGeneration++
        return true
    }

    fun onRelease(): Long {
        if (isReleased) return surfaceGeneration
        isReleased = true
        hasSurface = false
        width = 0
        height = 0
        isActivityResumed = false
        isWindowVisible = false
        frameCallbackScheduled = false
        hasFailed = false
        resetAppliedNativeSize()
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

    private fun resetAppliedNativeSize() {
        appliedNativeWidth = -1
        appliedNativeHeight = -1
    }
}
