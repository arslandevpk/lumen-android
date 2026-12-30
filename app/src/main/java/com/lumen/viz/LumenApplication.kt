package com.lumen.viz

import android.app.Application
import com.lumen.viz.diagnostics.LumenTelemetry
/* Disabled
import com.posthog.android.PostHogAndroid
import com.posthog.android.PostHogAndroidConfig
import sh.measure.android.Measure
import sh.measure.android.config.MeasureConfig
*/

class LumenApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        runCatching { LumenTelemetry.init(this, "https://52a35e40097d72a63906367772ae2bfb@o4512688538320896.ingest.us.sentry.io/4512688629678080", BuildConfig.DEBUG) }
            .onFailure { android.util.Log.w("Lumen", "Sentry unavailable") }
        /* Disabled
        runCatching { Measure.init(this, MeasureConfig()) }
            .onFailure { android.util.Log.w("LumenCapture", "Measure unavailable") }

        val config = PostHogAndroidConfig(
            projectToken = POSTHOG_PROJECT_TOKEN,
            host = POSTHOG_HOST
        )
        runCatching { PostHogAndroid.setup(this, config) }
            .onFailure { android.util.Log.w("LumenCapture", "PostHog unavailable") }
        */
        com.lumen.viz.diagnostics.LumenCapture.start(this)
    }

    /* Disabled
    private companion object {
        const val POSTHOG_PROJECT_TOKEN = "phc_r3qKh4DmGpk2fm63aGRmsaTBQDAr6TbasC4EWBSqAjN4"
        const val POSTHOG_HOST = "https://eu.i.posthog.com"
    }
    */
}
