package app.noisecut.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Filter biquad (resep RBJ), Direct Form II transposed. Latensi nol.
 * Saat [active] = false, sinyal lewat apa adanya.
 */
class Biquad {
    private var b0 = 1f
    private var b1 = 0f
    private var b2 = 0f
    private var a1 = 0f
    private var a2 = 0f
    private var z1 = 0f
    private var z2 = 0f
    var active = false
        private set
    var freq = 0f
        private set

    fun bypass() { active = false; reset() }

    fun highPass(rate: Int, f: Float, q: Float = 0.707f) {
        val w = 2.0 * PI * f / rate
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha, f)
    }

    fun notch(rate: Int, f: Float, q: Float) {
        val w = 2.0 * PI * f / rate
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        set(1.0, -2 * c, 1.0, 1 + alpha, -2 * c, 1 - alpha, f)
    }

    private fun set(nb0: Double, nb1: Double, nb2: Double, na0: Double, na1: Double, na2: Double, f: Float) {
        val wasActive = active
        b0 = (nb0 / na0).toFloat(); b1 = (nb1 / na0).toFloat(); b2 = (nb2 / na0).toFloat()
        a1 = (na1 / na0).toFloat(); a2 = (na2 / na0).toFloat()
        freq = f
        active = true
        if (!wasActive) reset()
    }

    fun reset() { z1 = 0f; z2 = 0f }

    fun process(x: Float): Float {
        if (!active) return x
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }

    fun processBlock(buf: FloatArray) {
        if (!active) return
        for (i in buf.indices) buf[i] = process(buf[i])
        // cegah denormal (angka super kecil yang memperlambat CPU)
        if (z1 > -1e-20f && z1 < 1e-20f) z1 = 0f
        if (z2 > -1e-20f && z2 < 1e-20f) z2 = 0f
    }
}
