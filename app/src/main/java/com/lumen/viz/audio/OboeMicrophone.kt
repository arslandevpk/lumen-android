package com.lumen.viz.audio

internal object OboeMicrophone {
    init { System.loadLibrary("lumen_mic") }

    external fun open(deviceId: Int, channels: Int): Long
    external fun info(handle: Long): IntArray
    external fun read(handle: Long, output: FloatArray): Int
    external fun takeDroppedFrames(handle: Long): Long
    external fun close(handle: Long)
}
