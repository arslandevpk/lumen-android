package com.lumen.testplayer

import android.app.Activity
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.widget.TextView

class MainActivity : Activity() {
    private var player: MediaPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = TextView(this).also { setContentView(it) }
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL)
            .build()
        player = MediaPlayer.create(this, R.raw.lumentest_audio, attributes, 0)
        val playback = checkNotNull(player) { "Could not open the CI audio fixture" }
        playback.isLooping = true
        playback.setVolume(1f, 1f)
        playback.start()
        status.text = "Playing CI audio"
    }

    override fun onDestroy() {
        player?.release()
        super.onDestroy()
    }
}
