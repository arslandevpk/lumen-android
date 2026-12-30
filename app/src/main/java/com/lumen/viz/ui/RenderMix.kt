package com.lumen.viz.ui

import com.lumen.viz.model.VizTheme

// Immutable palette snapshots shared with the active surface thread.
internal object RenderMix {
    @Volatile var current: VizTheme? = null
}
