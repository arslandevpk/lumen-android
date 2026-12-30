package com.lumen.viz.ui

import android.content.res.AssetManager
import android.view.Surface

/**
 * Thread-safe, atomic once-only native library loader isolated from Android
 * `System.loadLibrary` so concurrency behavior can be unit-tested on JVM.
 *
 * State transitions are published via a single immutable `@Volatile` reference:
 * `Unloaded` -> `Loaded` or `Failed(error)`. No caller can ever observe an
 * intermediate "attempted but not yet finished" state.
 */
internal class VulkanLibraryLoader(
    private val libraryName: String,
    private val loadLibrary: (String) -> Unit,
) {
    sealed class LoadState {
        object Unloaded : LoadState()
        object Loaded : LoadState()
        data class Failed(val error: Throwable) : LoadState()
    }

    @Volatile
    var state: LoadState = LoadState.Unloaded
        private set

    private val lock = Any()

    val isLoaded: Boolean
        get() = state === LoadState.Loaded

    val loadError: Throwable?
        get() = (state as? LoadState.Failed)?.error

    /**
     * Loads the library once and returns `true` iff loading succeeded.
     * Fast path is lock-free once [state] leaves [LoadState.Unloaded].
     */
    fun ensureLoaded(): Boolean {
        val current = state
        if (current !== LoadState.Unloaded) {
            return current === LoadState.Loaded
        }
        synchronized(lock) {
            val rechecked = state
            if (rechecked !== LoadState.Unloaded) {
                return rechecked === LoadState.Loaded
            }
            val nextState = try {
                loadLibrary(libraryName)
                LoadState.Loaded
            } catch (e: UnsatisfiedLinkError) {
                LoadState.Failed(e)
            } catch (e: SecurityException) {
                LoadState.Failed(e)
            }
            // Publish completed outcome atomically in a single volatile write.
            state = nextState
            return nextState === LoadState.Loaded
        }
    }
}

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

    private val loader = VulkanLibraryLoader(LIBRARY_NAME) { name ->
        System.loadLibrary(name)
    }

    val isLoaded: Boolean
        get() = loader.isLoaded

    val loadError: Throwable?
        get() = loader.loadError

    /**
     * Loads `liblumen_vulkan.so` once, atomically publishing the completed
     * outcome and capturing [UnsatisfiedLinkError] or [SecurityException].
     */
    fun ensureLoaded(): Boolean = loader.ensureLoaded()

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

    external fun setMix(handle: Long, low: Int, high: Int)
    external fun readMetrics(handle: Long, output: FloatArray)
}
