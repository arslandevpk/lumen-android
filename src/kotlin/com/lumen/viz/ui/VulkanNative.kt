package com.lumen.viz.ui

import android.content.res.AssetManager
import android.view.Surface

/**
 * JNI bridge to the native `lumen_vulkan` library.
 *
 * Package, object name, library name, and the four external method signatures
 * match the compiled native symbols in `src/cpp/VulkanPresetRenderer.cpp`:
 * - `Java_com_lumen_viz_ui_VulkanNative_create`
 * - `Java_com_lumen_viz_ui_VulkanNative_resize`
 * - `Java_com_lumen_viz_ui_VulkanNative_render`
 * - `Java_com_lumen_viz_ui_VulkanNative_destroy`
 *
 * Ownership and threading contract:
 * - All four native methods MUST be serialized on a single rendering thread.
 * - [create] returns `0L` on failure. A nonzero handle owns a native renderer
 *   and must be passed to [destroy] exactly once on the owning thread before
 *   the underlying [Surface] is released.
 * - The native renderer stores a raw `AAssetManager*` without retaining a Java
 *   global reference; callers must keep a strong reference to [AssetManager]
 *   for the entire lifetime of the handle.
 * - Required R8/ProGuard keep rule:
 *   ```
 *   -keep class com.lumen.viz.ui.VulkanNative {
 *       native <methods>;
 *   }
 *   ```
 */
internal object VulkanNative {
    internal const val LIBRARY_NAME: String = "lumen_vulkan"

    @Volatile
    private var loadAttempted: Boolean = false

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var loadError: Throwable? = null
        private set

    private val loadLock = Any()

    /**
     * Loads `liblumen_vulkan.so` once, capturing [UnsatisfiedLinkError] or
     * [SecurityException] instead of crashing the caller on unsupported devices
     * or missing native libraries.
     */
    fun ensureLoaded(): Boolean {
        if (loadAttempted) return isLoaded
        synchronized(loadLock) {
            if (loadAttempted) return isLoaded
            loadAttempted = true
            try {
                System.loadLibrary(LIBRARY_NAME)
                isLoaded = true
                loadError = null
            } catch (e: UnsatisfiedLinkError) {
                isLoaded = false
                loadError = e
            } catch (e: SecurityException) {
                isLoaded = false
                loadError = e
            }
            return isLoaded
        }
    }

    /**
     * Creates a native Vulkan renderer bound to [surface].
     * Returns `0L` if initialization fails.
     */
    external fun create(
        surface: Surface,
        assets: AssetManager,
        presetId: String,
    ): Long

    /**
     * Notifies the native renderer of surface dimension changes.
     * Negative values are clamped to 0 in native code; zero dimensions suspend
     * swapchain rendering until a positive size is supplied.
     */
    external fun resize(
        handle: Long,
        width: Int,
        height: Int,
    )

    /**
     * Renders one frame on the owning render thread.
     *
     * Native contract:
     * - [monoPcm]: normalized mono samples in `[-1, 1]`. Empty resets native DSP.
     * - [bands]: currently ignored by native JNI (pass `EMPTY_FLOAT_ARRAY`).
     * - [spectrum]: if non-empty, up to 128 values override internal FFT display.
     *   Pass `EMPTY_FLOAT_ARRAY` to preserve independent native DSP.
     * - [intensity]: clamped to `[0, 1]` in native code; non-finite coerces to 0.
     * - [sampleRateHz]: valid range `[8000, 384000]`; changes reset native DSP.
     * - [frameTimeNanos]: monotonic timestamp in nanoseconds.
     */
    external fun render(
        handle: Long,
        monoPcm: FloatArray,
        bands: FloatArray,
        spectrum: FloatArray,
        intensity: Float,
        sampleRateHz: Int,
        frameTimeNanos: Long,
    )

    /**
     * Releases and deletes a native renderer handle. Safe to call with `0L`.
     */
    external fun destroy(handle: Long)
}
