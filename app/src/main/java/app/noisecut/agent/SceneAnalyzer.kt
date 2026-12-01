package app.noisecut.agent

import app.noisecut.dsp.SpectralGateDenoiser
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * "Telinga" agen. Membaca suara MENTAH (sebelum diolah) supaya keputusan tidak goyah
 * oleh hasil olahannya sendiri, lalu tiap ±0,5 detik merangkum ciri-ciri suasana.
 *
 * Ciri yang dibaca: lantai bising, naik-turunnya bising, ada suara bernada atau tidak (pitch),
 * panjang frasa bernada (nyanyi vs bicara), dengung 50/60 Hz, angin/gemuruh, hentakan.
 */
class SceneAnalyzer(private val rate: Int, private val dn: SpectralGateDenoiser) {

    data class Features(
        val levelDb: Float,          // rata-rata level masukan (dBFS)
        val noiseFloorDb: Float,     // lantai bising (dBFS)
        val noiseStdDb: Float,       // naik-turun level saat tidak ada suara bernada
        val voicedFraction: Float,   // porsi waktu yang bernada (0..1)
        val avgRunSec: Float,        // rata-rata panjang frasa bernada
        val pitchGlide: Float,       // rata-rata perubahan nada per langkah (semitone)
        val pitchHz: Float,          // nada terakhir yang terbaca
        val lowRatio: Float,         // porsi energi < 150 Hz (angin/gemuruh)
        val flatness: Float,         // 0 = bernada, 1 = desis rata
        val snrDb: Float,            // perkiraan suara vs bising
        val hum50Db: Float,          // seberapa menonjol deret 50/100/150 Hz
        val hum60Db: Float,          // idem 60/120/180 Hz
        val impulsesPerSec: Float    // hentakan (ketukan, tepuk, ketikan)
    )

    // ---- jendela rangkuman ----
    private val windowFrames = max(1, (0.5f * dn.framesPerSec).roundToInt())
    private val frameDb = FloatArray(windowFrames)
    private val frameVoiced = BooleanArray(windowFrames)
    private var fi = 0
    private val floorHistory = ArrayDeque<Float>()
    private val nvMeans = ArrayDeque<Float>()
    private var lastStd = 0f
    private var lowE = 0.0
    private var allE = 0.0
    private var lp = 0f
    private val lpA = (1.0 - kotlin.math.exp(-2.0 * PI * 150.0 / rate)).toFloat()
    private var flatSum = 0f
    private var flatCnt = 0
    private var snrSum = 0f
    private var impulses = 0
    private var prevFrameDb = -120f

    // ---- pitch (sinyal diturunkan ke ~12 kHz) ----
    private val dec = max(1, (rate / 12000.0).roundToInt())
    private val dr = rate / dec
    private val minLag = dr / 1000
    private val maxLag = dr / 70
    private val win = (dr * 0.032).toInt()
    private val ringLen = win + maxLag + 1
    private val ring = FloatArray(ringLen)
    private val lin = FloatArray(ringLen)
    private val pre = DoubleArray(ringLen + 1)
    private var rpos = 0
    private var decAcc = 0f
    private var decCnt = 0
    private val stepLen = max(1, dr / 50) // tiap 20 ms
    private var stepCnt = 0
    private var voicedNow = false
    private var sinceVoiced = 1000
    /** Ada suara bernada barusan (±100 ms terakhir). Dipakai untuk menahan perkiraan bising. */
    val voicedRecently get() = sinceVoiced < 5
    private var voicedSteps = 0
    private var totalSteps = 0
    private var runSteps = 0
    private var avgRun = 0f
    private var glideSum = 0f
    private var glideCnt = 0
    private var lastPitch = 0f
    private var shownPitch = 0f
    private var lastFloorDb = 0f // belum tahu lantai bising → belum menilai nada

    // ---- dengung: Goertzel 1 detik ----
    private val humFreqs: FloatArray
    private val humCoef: FloatArray
    private val gs1: FloatArray
    private val gs2: FloatArray
    private var gN = 0
    private val gLen = dr
    private var hum50 = 0f
    private var hum60 = 0f

    init {
        val f = ArrayList<Float>()
        for (m in floatArrayOf(50f, 60f)) for (h in 1..3) {
            val c = m * h; val d = m * 0.25f
            f.add(c); f.add(c - d); f.add(c + d)
        }
        humFreqs = f.toFloatArray()
        humCoef = FloatArray(humFreqs.size) { (2 * cos(2 * PI * humFreqs[it] / dr)).toFloat() }
        gs1 = FloatArray(humFreqs.size); gs2 = FloatArray(humFreqs.size)
    }

    /** Dipanggil tiap hop dengan suara mentah, SETELAH denoiser memproses hop itu. */
    fun analyze(raw: FloatArray): Features? {
        var e = 0.0
        for (x in raw) {
            e += x * x
            lp += lpA * (x - lp)
            lowE += lp * lp; allE += x * x
            decAcc += x; decCnt++
            if (decCnt == dec) { pushDecimated(decAcc / dec); decAcc = 0f; decCnt = 0 }
        }
        val db = (10 * log10(e / raw.size + 1e-12)).toFloat()
        if (db - prevFrameDb > 12f && !voicedNow && db > lastFloorDb + 15f) impulses++
        prevFrameDb = db
        frameDb[fi] = db; frameVoiced[fi] = voicedNow

        // ciri spektral dari denoiser
        val lo = max(1, (100f / dn.binHz).toInt()); val hi = minOf(dn.bins - 1, (6000f / dn.binHz).toInt())
        var sumP = 0.0; var sumN = 0.0; var sumLn = 0.0
        for (k in lo..hi) { val p = dn.power[k]; sumP += p; sumN += dn.noise[k]; sumLn += ln(p.toDouble()) }
        val cnt = hi - lo + 1
        if (!voicedNow) {
            val geo = kotlin.math.exp(sumLn / cnt); val ari = sumP / cnt
            flatSum += (geo / ari).toFloat(); flatCnt++
        }
        snrSum += (10 * log10(sumP / (sumN + 1e-12))).toFloat()

        fi++
        if (fi < windowFrames) return null
        fi = 0
        return summarize()
    }

    private fun summarize(): Features {
        // lantai bising diambil dari frame tanpa suara bernada bila cukup banyak
        val quiet = (0 until windowFrames).filter { !frameVoiced[it] }.map { frameDb[it] }
        val src = if (quiet.size >= windowFrames / 5) quiet.toFloatArray() else frameDb.copyOf()
        src.sort()
        val p10 = src[(src.size * 0.1f).toInt()]
        floorHistory.addLast(p10); if (floorHistory.size > 6) floorHistory.removeFirst() // ingat 3 dtk
        val floor = floorHistory.min()
        lastFloorDb = floor
        var mean = 0f; for (d in frameDb) mean += d; mean /= windowFrames
        // naik-turun bising: level per blok ±21 ms (≥ 1 siklus dengung 50 Hz), hanya blok yang jauh
        // (±45 ms) dari suara bernada, lalu digabung dengan pergeseran rata-rata antar jendela (3 dtk)
        val near = BooleanArray(windowFrames)
        val pad = max(1, (0.045f * dn.framesPerSec).roundToInt())
        for (i in 0 until windowFrames) if (frameVoiced[i]) for (j in max(0, i - pad)..minOf(windowFrames - 1, i + pad)) near[j] = true
        val g = max(1, (0.021f * dn.framesPerSec).roundToInt())
        val blocks = ArrayList<Float>()
        var i0 = 0
        while (i0 + g <= windowFrames) {
            var ok = true; var pw = 0.0
            for (j in i0 until i0 + g) { if (near[j]) ok = false; pw += Math.pow(10.0, frameDb[j] / 10.0) }
            if (ok) blocks.add((10 * log10(pw / g)).toFloat())
            i0 += g
        }
        // statistik tahan-pencilan (median & MAD): sisa suara yang lolos tidak merusak penilaian
        // jeda terlalu sedikit untuk menilai bising → pegang penilaian terakhir
        var within = -1f
        if (blocks.size >= 6) {
            blocks.sort()
            val med = blocks[blocks.size / 2]
            val dev = blocks.map { abs(it - med) }.sorted()
            val mad = 1.4826f * dev[dev.size / 2]
            within = mad * mad
            nvMeans.addLast(med); if (nvMeans.size > 6) nvMeans.removeFirst()
        }
        val std = if (within < 0f) lastStd else {
            var between = 0f
            if (nvMeans.size > 1) { val mm = nvMeans.average().toFloat(); for (v in nvMeans) between += (v - mm) * (v - mm); between /= nvMeans.size }
            sqrt(within + between)
        }
        lastStd = std
        // frasa yang masih berjalan dan sudah lebih panjang dari rata-rata ikut dihitung
        val runNow = runSteps * 0.02f
        val run = if (runNow > avgRun) max(avgRun, runNow) else avgRun
        val f = Features(
            levelDb = mean,
            noiseFloorDb = floor,
            noiseStdDb = std,
            voicedFraction = if (totalSteps > 0) voicedSteps.toFloat() / totalSteps else 0f,
            avgRunSec = run,
            pitchGlide = if (glideCnt > 0) glideSum / glideCnt else 0f,
            pitchHz = shownPitch,
            lowRatio = if (allE > 0) (lowE / allE).toFloat() else 0f,
            flatness = if (flatCnt > 0) flatSum / flatCnt else 0f,
            snrDb = snrSum / windowFrames,
            hum50Db = hum50, hum60Db = hum60,
            impulsesPerSec = impulses * 2f
        )
        lowE = 0.0; allE = 0.0; flatSum = 0f; flatCnt = 0; snrSum = 0f; impulses = 0
        voicedSteps = 0; totalSteps = 0; glideSum = 0f; glideCnt = 0
        return f
    }

    private fun pushDecimated(x: Float) {
        ring[rpos] = x; rpos = (rpos + 1) % ringLen
        goertzel(x)
        if (++stepCnt >= stepLen) { stepCnt = 0; pitchStep() }
    }

    private fun goertzel(x: Float) {
        val w = (0.5 - 0.5 * cos(2 * PI * gN / gLen)).toFloat()
        val xv = x * w
        for (i in humFreqs.indices) {
            val s = xv + humCoef[i] * gs1[i] - gs2[i]
            gs2[i] = gs1[i]; gs1[i] = s
        }
        if (++gN < gLen) return
        val pw = FloatArray(humFreqs.size) { gs1[it] * gs1[it] + gs2[it] * gs2[it] - humCoef[it] * gs1[it] * gs2[it] }
        fun score(base: Int): Float {
            var s = 0f
            for (h in 0 until 3) {
                val i = base + h * 3
                val side = 0.5f * (pw[i + 1] + pw[i + 2]) + 1e-12f
                // abaikan dengung yang terlalu kecil untuk didengar (< ~ -80 dBFS)
                val absDb = 10 * log10(pw[i] / (gLen * gLen / 16f) + 1e-12f)
                s += if (absDb < -80f) 0f else 10 * log10(pw[i] / side + 1e-12f)
            }
            return s / 3
        }
        hum50 = score(0); hum60 = score(9)
        gs1.fill(0f); gs2.fill(0f); gN = 0
    }

    private fun pitchStep() {
        // urutkan ring menjadi linear (tertua dulu)
        for (i in 0 until ringLen) lin[i] = ring[(rpos + i) % ringLen]
        pre[0] = 0.0
        for (i in 0 until ringLen) pre[i + 1] = pre[i] + lin[i] * lin[i]
        val e0 = pre[win]
        totalSteps++
        var best = 0.0; var bestLag = 0
        if (e0 > 1e-9 * win) {
            // cari puncak SETELAH korelasi sempat jatuh (cegah salah baca pada sinyal yang halus/bas)
            var dipped = false
            for (l in minLag..maxLag) {
                var num = 0.0
                for (i in 0 until win) num += lin[i] * lin[i + l]
                val el = pre[l + win] - pre[l]
                val r = num / sqrt(e0 * el + 1e-20)
                if (!dipped) { if (r < 0.3) dipped = true; continue }
                if (r > best) { best = r; bestLag = l }
            }
            if (bestLag >= maxLag - 1) best = 0.0 // puncak di tepi = bukan nada sungguhan
        }
        val levelDb = (10 * log10(e0 / win + 1e-12)).toFloat()
        // sangat periodik = pasti bernada; agak periodik = bernada bila juga di atas lantai bising
        val voiced = levelDb > -70f && (best > 0.85 || (best > 0.7 && levelDb > lastFloorDb + 6f))
        if (voiced) {
            val f = dr.toFloat() / bestLag
            if (lastPitch > 0f) { glideSum += abs(12f * log2(f / lastPitch)); glideCnt++ }
            lastPitch = f; shownPitch = f
            voicedSteps++; runSteps++
        } else {
            if (runSteps >= 3) { // frasa >= 60 ms
                val d = runSteps * 0.02f
                avgRun = if (avgRun == 0f) d else 0.7f * avgRun + 0.3f * d
            }
            runSteps = 0; lastPitch = 0f
        }
        voicedNow = voiced
        sinceVoiced = if (voiced) 0 else sinceVoiced + 1
    }
}
