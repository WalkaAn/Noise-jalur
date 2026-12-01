package app.noisecut.dsp

import kotlin.math.abs
import kotlin.math.log10

/**
 * Penekan feedback (howling) adaptif: mencari satu nada murni yang menonjol, menetap, dan
 * TIDAK punya saudara harmonik (vokal selalu punya harmonik; feedback biasanya nada tunggal),
 * lalu memasang notch sempit di frekuensi itu. Notch dilepas lagi bila lama tidak dibutuhkan.
 */
class FeedbackSuppressor(private val rate: Int, private val binHz: Float, framesPerSec: Float) {
    private val maxNotches = 6
    private val notches = Array(maxNotches) { Biquad() }
    private val lastHit = LongArray(maxNotches)
    private val confirmFrames = (0.25f * framesPerSec).toInt().coerceAtLeast(3)
    private val releaseFrames = (45f * framesPerSec).toLong()
    private var candBin = -1
    private var candCount = 0
    private var candLastDb = -200f
    private var frame = 0L
    private val scratch = FloatArray(1024)

    var enabled = false
    /** Jumlah kejadian feedback yang ditangani sejak mulai (dibaca agen/UI). */
    var events = 0
        private set
    val activeFreqs: List<Float> get() = notches.filter { it.active }.map { it.freq }

    fun reset() {
        notches.forEach { it.bypass() }; candBin = -1; candCount = 0; events = 0
    }

    fun process(buf: FloatArray) {
        if (!enabled) return
        for (b in notches) b.processBlock(buf)
    }

    /** Dipanggil tiap frame dengan spektrum daya masukan denoiser. */
    fun analyze(power: FloatArray) {
        frame++
        if (!enabled) return
        // lepas notch yang sudah lama tidak dipicu
        for (i in 0 until maxNotches) if (notches[i].active && frame - lastHit[i] > releaseFrames) notches[i].bypass()

        val lo = (150f / binHz).toInt().coerceAtLeast(4)
        val hi = minOf((10000f / binHz).toInt(), power.size - 4)
        if (hi <= lo + 8) return
        var kMax = lo
        for (k in lo..hi) if (power[k] > power[kMax]) kMax = k
        val peak = power[kMax]
        val m = hi - lo + 1
        val s = if (scratch.size >= m) scratch else FloatArray(m)
        System.arraycopy(power, lo, s, 0, m)
        s.sort(0, m)
        val median = s[m / 2]
        val pmr = db(peak / median)
        val side = 0.5f * (power[kMax - 3] + power[kMax + 3])
        val pnpr = db(peak / side)
        // saudara harmonik: vokal punya energi di 2f atau f/2
        val k2 = kMax * 2
        val kh = kMax / 2
        val sib = maxOf(if (k2 < power.size) power[k2] else 0f, if (kh > 1) power[kh] else 0f)
        val sibDb = db(peak / (sib + 1e-12f))

        val looksHowl = pmr > 30f && pnpr > 15f && sibDb > 25f
        if (looksHowl && candBin >= 0 && abs(kMax - candBin) <= 1) {
            val now = db(peak)
            if (now >= candLastDb - 1f) candCount++ else candCount = 0
            candLastDb = now
        } else if (looksHowl) {
            candBin = kMax; candCount = 1; candLastDb = db(peak)
        } else {
            candBin = -1; candCount = 0
        }
        if (candCount >= confirmFrames) {
            placeNotch(refine(power, kMax))
            candBin = -1; candCount = 0
        }
    }

    private fun refine(p: FloatArray, k: Int): Float {
        val a = log10(p[k - 1]); val b = log10(p[k]); val c = log10(p[k + 1])
        val d = a - 2 * b + c
        val off = if (abs(d) > 1e-9f) 0.5f * (a - c) / d else 0f
        return (k + off.coerceIn(-0.5f, 0.5f)) * binHz
    }

    private fun placeNotch(f: Float) {
        // sudah ada notch dekat situ? perdalam dengan memperbarui waktunya saja
        for (i in 0 until maxNotches) if (notches[i].active && abs(notches[i].freq - f) < binHz) { lastHit[i] = frame; return }
        var slot = notches.indexOfFirst { !it.active }
        if (slot < 0) slot = lastHit.indices.minByOrNull { lastHit[it] } ?: 0
        notches[slot].notch(rate, f, 12f)
        lastHit[slot] = frame
        events++
    }

    private fun db(x: Float) = 10f * log10(x.coerceAtLeast(1e-20f))
}
