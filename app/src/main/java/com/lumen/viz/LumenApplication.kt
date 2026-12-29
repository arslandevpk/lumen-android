package com.lumen.viz

import android.app.Application
import com.posthog.android.PostHogAndroid
import com.posthog.android.PostHogAndroidConfig
import sh.measure.android.Measure
import sh.measure.android.config.MeasureConfig

class LumenApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Measure.init(this, MeasureConfig())

        val config = PostHogAndroidConfig(
            projectToken = POSTHOG_PROJECT_TOKEN,
            host = POSTHOG_HOST
        )
        PostHogAndroid.setup(this, config)
        com.lumen.viz.diagnostics.LumenCapture.start(this)
    }

    private companion object {
        const val POSTHOG_PROJECT_TOKEN = "phc_r3qKh4DmGpk2fm63aGRmsaTBQDAr6TbasC4EWBSqAjN4"
        const val POSTHOG_HOST = "https://eu.i.posthog.com"
    }
}
