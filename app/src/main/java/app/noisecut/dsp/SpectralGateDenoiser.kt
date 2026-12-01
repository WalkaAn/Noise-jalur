package app.noisecut.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Peredam bising spektral adaptif (mirip Wiener), kausal.
 *
 * Ukuran frame mengikuti sample rate supaya jeda tetap ~10,7 ms
 * (512 sampel @48 kHz). Versi lama: 512 sampel @16 kHz = 32 ms.
 * Semua kecepatan di [Params] dalam satuan WAKTU, jadi perilakunya sama di 44,1/48/96 kHz.
 */
class SpectralGateDenoiser(
    val sampleRate: Int = 48000,
    @Volatile var params: Params = Params()
) : Denoiser {

    data class Params(
        val strength: Float = 1.0f,          // 0..2.5  seberapa agresif memotong bising
        val floorGain: Float = 0.08f,        // gain minimum (cegah suara "robot"/musical noise)
        val noiseRiseDbPerSec: Float = 0.8f, // seberapa cepat perkiraan bising boleh naik
        val noiseFallMs: Float = 70f,        // seberapa cepat perkiraan bising turun
        val gainAttackMs: Float = 4f,        // gain membuka (suara datang) — cepat agar konsonan tidak terpotong
        val gainReleaseMs: Float = 40f,      // gain menutup (suara pergi)
        val tonalGuard: Boolean = false,     // lindungi nada panjang/harmonik (vokal nyanyi)
        val learnMs: Float = 250f            // masa belajar bising di awal
    )

    companion object {
        /** Pangkat dua terdekat ke atas dari rate/94 → ~10,7 ms. */
        fun frameSizeFor(rate: Int): Int {
            val t = max(rate / 94, 64)
            return Integer.highestOneBit(t - 1) shl 1
        }
    }

    val n = frameSizeFor(sampleRate)
    override val hopSize = n / 2
    val bins = n / 2 + 1
    val binHz = sampleRate.toFloat() / n
    /** Jeda olah total dalam sampel (penampungan 1 hop + 1 hop algoritma). */
    val latencySamples = n
    val framesPerSec = sampleRate.toFloat() / hopSize

    private val window = FloatArray(n) { sqrt(0.5 * (1 - cos(2 * PI * it / n))).toFloat() } // sqrt-Hann
    private val frame = FloatArray(n)
    private val ola = FloatArray(n)
    private val re = FloatArray(n)
    private val im = FloatArray(n)
    private val out = FloatArray(hopSize)
    private val target = FloatArray(bins)
    private val protect = BooleanArray(bins)

    /** Spektrum daya masukan frame terakhir (dibaca penganalisis/agen). */
    val power = FloatArray(bins)
    /** Perkiraan spektrum bising saat ini. */
    val noise = FloatArray(bins)
    /** Gain per bin yang sedang dipakai. */
    val gain = FloatArray(bins) { 1f }
    /** Daya yang dihaluskan ±25 ms (dasar perkiraan bising, lebih stabil dari daya mentah). */
    private val smoothPow = FloatArray(bins)
    /**
     * Diisi Pipeline dari telinga agen: true saat ada suara bernada (vokal).
     * Selama itu perkiraan bising hanya boleh turun, tidak boleh naik — supaya vokal tidak "dipelajari" sebagai bising.
     */
    @Volatile var holdNoise = false
    var frames = 0
        private set

    // koefisien per-frame, dihitung ulang hanya saat params berganti
    private var cached: Params? = null
    private var riseF = 1f
    private var fallA = 0f
    private var attA = 0f
    private var relA = 0f
    private var learnFrames = 8
    private var effStrength = -1f
    private var effFloor = -1f
    private val smA = exp(-1f / (0.025f * framesPerSec))
    private val bias = 1.6f // koreksi: pelacak minimum cenderung di bawah rata-rata bising
    private val slew = 1f - exp(-1f / (0.5f * framesPerSec)).toFloat() // param lunak ~0,5 dtk

    private fun alpha(ms: Float) = exp(-1f / max(ms / 1000f * framesPerSec, 1e-3f))

    private fun recompute(p: Params) {
        riseF = 10f.pow(p.noiseRiseDbPerSec / 10f / framesPerSec)
        fallA = alpha(p.noiseFallMs)
        attA = alpha(p.gainAttackMs)
        relA = alpha(p.gainReleaseMs)
        learnFrames = max(1, (p.learnMs / 1000f * framesPerSec).toInt())
        cached = p
    }

    override fun reset() {
        frame.fill(0f); ola.fill(0f); noise.fill(0f); gain.fill(1f); power.fill(0f); smoothPow.fill(0f); frames = 0
        effStrength = -1f; effFloor = -1f
    }

    override fun process(hop: FloatArray): FloatArray {
        require(hop.size == hopSize)
        val p = params
        if (p !== cached) recompute(p)
        // kekuatan & floor bergeser lembut (tidak meloncat saat agen/pengguna mengubah)
        if (effStrength < 0f) { effStrength = p.strength; effFloor = p.floorGain }
        effStrength += (p.strength - effStrength) * slew
        effFloor += (p.floorGain - effFloor) * slew

        System.arraycopy(frame, hopSize, frame, 0, hopSize)
        System.arraycopy(hop, 0, frame, hopSize, hopSize)
        for (i in 0 until n) { re[i] = frame[i] * window[i]; im[i] = 0f }
        Fft.transform(re, im)

        for (k in 0 until bins) power[k] = re[k] * re[k] + im[k] * im[k] + 1e-12f

        if (p.tonalGuard) {
            protect.fill(false)
            for (k in 3 until bins - 3) {
                val pk = power[k]
                if (pk >= power[k - 1] && pk >= power[k + 1] && pk > 4f * 0.5f * (power[k - 3] + power[k + 3])) {
                    protect[k - 1] = true; protect[k] = true; protect[k + 1] = true
                }
            }
        }

        val learning = frames < learnFrames
        val hold = holdNoise
        for (k in 0 until bins) {
            val pw = power[k]
            val sp = if (frames == 0) pw else smA * smoothPow[k] + (1 - smA) * pw
            smoothPow[k] = sp
            if (learning) {
                noise[k] = if (frames == 0) sp else (noise[k] * frames + sp) / (frames + 1)
            } else if (sp < noise[k]) {
                noise[k] = fallA * noise[k] + (1 - fallA) * sp
            } else if (!hold && !(p.tonalGuard && protect[k])) {
                noise[k] = noise[k] * riseF
            }
            val nEst = if (learning) noise[k] else noise[k] * bias
            target[k] = max(effFloor, min(1f, 1f - effStrength * nEst / pw))
        }
        // perataan antar-bin: kurangi "musical noise"
        var prev = target[0]
        for (k in 0 until bins) {
            val cur = target[k]
            val next = if (k + 1 < bins) target[k + 1] else cur
            val t = 0.25f * prev + 0.5f * cur + 0.25f * next
            prev = cur
            val a = if (t > gain[k]) attA else relA
            gain[k] = a * gain[k] + (1 - a) * t
            re[k] *= gain[k]; im[k] *= gain[k]
            if (k in 1 until n / 2) { re[n - k] = re[k]; im[n - k] = -im[k] }
        }
        frames++
        Fft.transform(re, im, inverse = true)
        for (i in 0 until n) ola[i] += re[i] * window[i]
        System.arraycopy(ola, 0, out, 0, hopSize)
        System.arraycopy(ola, hopSize, ola, 0, hopSize)
        ola.fill(0f, hopSize, n)
        return out
    }
}
