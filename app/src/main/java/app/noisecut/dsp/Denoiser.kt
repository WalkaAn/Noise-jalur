package app.noisecut.dsp

/** Kontrak pengolah noise. Ganti implementasinya (RNNoise/DeepFilterNet/TFLite) tanpa menyentuh UI/audio. */
interface Denoiser {
    val hopSize: Int
    /**
     * Terima tepat [hopSize] sampel float (-1..1), kembalikan [hopSize] sampel bersih.
     * Array hasil boleh dipakai ulang oleh mesin (tanpa alokasi per blok = tanpa jeda GC),
     * jadi pemanggil harus segera menyalinnya.
     */
    fun process(hop: FloatArray): FloatArray
    fun reset()
}
