package com.lumen.viz.ui
internal object VulkanNative {
    init { System.loadLibrary("lumen_vulkan") }
    external fun create(
        surface: android.view.Surface,
        assets: android.content.res.AssetManager,
        presetId: String,
    ): Long
    external fun resize(handle: Long, width: Int, height: Int)
    external fun render(
        handle: Long,
        monoPcm: FloatArray, // normalized samples in [-1, 1]; variable length
        bands: FloatArray, // 48 smoothed levels in [0, 1]
        spectrum: FloatArray, // 128 levels in [0, 1]
        intensity: Float, // frame intensity in [0, 1]
        sampleRateHz: Int,
        frameTimeNanos: Long,
    )
    external fun destroy(handle: Long)
}
