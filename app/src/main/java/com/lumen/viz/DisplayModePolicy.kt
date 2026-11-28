package com.lumen.viz

import android.view.Display
import kotlin.math.abs

internal object DisplayModePolicy {
    fun select(
        supportedModes: Array<Display.Mode>,
        currentMode: Display.Mode,
        requestedRate: Float,
        useVeloRefreshPolicy: Boolean,
    ): Display.Mode? {
        val nativeModes = supportedModes.filter {
            (it.physicalWidth == 1264 && it.physicalHeight == 2780) ||
                (it.physicalWidth == 2780 && it.physicalHeight == 1264)
        }
        val availableModes = nativeModes.ifEmpty {
            supportedModes.filter {
                it.physicalWidth == currentMode.physicalWidth &&
                    it.physicalHeight == currentMode.physicalHeight
            }
        }
        return if (useVeloRefreshPolicy) {
            availableModes.firstOrNull { abs(it.refreshRate - 120f) < 0.5f }
                ?: availableModes.firstOrNull { abs(it.refreshRate - 90f) < 0.5f }
                ?: availableModes.firstOrNull { abs(it.refreshRate - 60f) < 0.5f }
        } else {
            availableModes.minByOrNull { abs(it.refreshRate - requestedRate) }
        }
    }
}
