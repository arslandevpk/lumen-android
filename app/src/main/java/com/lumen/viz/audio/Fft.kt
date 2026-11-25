package com.lumen.viz.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

object Fft {
    /** Hann-windowed radix-2 FFT. Returns magnitudes for bins 0 until n/2, normalised by n. */
    fun magnitudes(input: FloatArray): FloatArray {
        val n = input.size
        val re = FloatArray(n)
        val im = FloatArray(n)
        for (i in 0 until n) {
            val w = 0.5f - 0.5f * cos(2.0 * PI * i / (n - 1)).toFloat()
            re[i] = input[i] * w
        }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wr = cos(ang).toFloat()
            val wi = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var cr = 1f
                var ci = 0f
                for (k in 0 until len / 2) {
                    val a = i + k
                    val b = a + len / 2
                    val tr = re[b] * cr - im[b] * ci
                    val ti = re[b] * ci + im[b] * cr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
        return FloatArray(n / 2) { hypot(re[it], im[it]) / n }
    }
}
