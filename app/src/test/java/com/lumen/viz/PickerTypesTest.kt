package com.lumen.viz

import org.junit.Assert.*
import org.junit.Test

class PickerTypesTest {
    @Test fun onlyMilkAndZip() {
        for (name in listOf("Night.MILK", "one.two.zip", "Mix.ZiP")) assertTrue(PickerTypes.preset(name))
        for (name in listOf("x.milk.txt", "file.7z", "x.mp3", ".zip", "image.png", "milk"))
            assertFalse(PickerTypes.preset(name))
        assertFalse("*/*" in PickerTypes.presets)
    }
    @Test fun audioNamesOnly() {
        for (name in listOf("a.MP3", "b.Opus", "c.flac", "d.M4A", "e.wav")) assertTrue(PickerTypes.track(name))
        for (name in listOf("x.mp4", "song.wav.zip", "x.milk", "x.txt", "mp3", ".mp3", "x.m3u"))
            assertFalse(PickerTypes.track(name))
    }
}
