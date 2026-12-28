package com.lumen.viz

import android.app.Application
import sh.measure.android.Measure
import sh.measure.android.config.MeasureConfig

class LumenApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Measure.init(this, MeasureConfig())
    }
}
