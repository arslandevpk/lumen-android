package com.lumen.viz.ui.velo

import com.lumen.viz.audio.FilePlaybackSample
import com.lumen.viz.model.VizMode

internal data class VeloPlaybackRender(
    val capture: FilePlaybackSample,
    val effectiveFftSize: Int?,
    val audio: PresetAudioResponse,
    val renderedAtNanos: Long,
)

internal data class VeloRenderSnapshot(
    val width: Int,
    val height: Int,
    val frameCount: Long,
    val firstFrameNanos: Long,
    val lastFrameNanos: Long,
)

internal object VeloRenderMetrics {
    private data class MutableSnapshot(
        var width: Int = 0,
        var height: Int = 0,
        var frameCount: Long = 0,
        var firstFrameNanos: Long = 0,
        var lastFrameNanos: Long = 0,
        var playback: VeloPlaybackRender? = null,
    )

    private val snapshots = mutableMapOf<VizMode, MutableSnapshot>()

    @Synchronized
    fun begin(mode: VizMode) {
        snapshots[mode] = MutableSnapshot()
    }

    @Synchronized
    fun surfaceChanged(mode: VizMode, width: Int, height: Int) {
        val snapshot = snapshots.getOrPut(mode) { MutableSnapshot() }
        snapshot.width = width
        snapshot.height = height
    }

    @Synchronized
    fun rendered(
        mode: VizMode,
        playback: FilePlaybackSample?,
        effectiveFftSize: Int?,
        audio: PresetAudioResponse,
    ) {
        val frameTimeNanos = System.nanoTime()
        val snapshot = snapshots.getOrPut(mode) { MutableSnapshot() }
        if (snapshot.frameCount == 0L) snapshot.firstFrameNanos = frameTimeNanos
        snapshot.lastFrameNanos = frameTimeNanos
        snapshot.frameCount++
        snapshot.playback = playback?.let { VeloPlaybackRender(it, effectiveFftSize, audio, frameTimeNanos) }
    }

    @Synchronized
    fun playbackSnapshot(mode: VizMode): VeloPlaybackRender? = snapshots[mode]?.playback

    @Synchronized
    fun resetFrames(mode: VizMode) {
        snapshots[mode]?.apply {
            frameCount = 0
            firstFrameNanos = 0
            lastFrameNanos = 0
        }
    }

    @Synchronized
    fun snapshot(mode: VizMode): VeloRenderSnapshot? =
        snapshots[mode]?.let {
            VeloRenderSnapshot(it.width, it.height, it.frameCount, it.firstFrameNanos, it.lastFrameNanos)
        }
}
