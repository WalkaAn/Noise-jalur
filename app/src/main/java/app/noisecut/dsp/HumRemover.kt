package app.noisecut.dsp

/**
 * Pembuang dengung listrik (50 Hz di Indonesia, 60 Hz di sebagian negara) beserta harmoniknya.
 * Notch sangat sempit (Q tinggi) supaya suara di sekitarnya hampir tidak tersentuh.
 */
class HumRemover(private val rate: Int) {
    private val notches = Array(6) { Biquad() }
    var enabled = false
        private set
    var mainsHz = 50f
        private set
    var harmonics = 0
        private set

    fun configure(on: Boolean, mains: Float, count: Int) {
        if (on == enabled && mains == mainsHz && count == harmonics) return
        enabled = on; mainsHz = mains; harmonics = count.coerceIn(0, notches.size)
        for (i in notches.indices) {
            val f = mains * (i + 1)
            if (on && i < harmonics && f < rate * 0.45f) notches[i].notch(rate, f, 30f) else notches[i].bypass()
        }
    }

    fun process(buf: FloatArray) {
        if (!enabled) return
        for (b in notches) b.processBlock(buf)
    }
}
