package app.noisecut.audio

import app.noisecut.agent.NoiseAgent
import app.noisecut.agent.ProcessConfig
import app.noisecut.agent.SceneAnalyzer
import app.noisecut.dsp.Biquad
import app.noisecut.dsp.Denoiser
import app.noisecut.dsp.FeedbackSuppressor
import app.noisecut.dsp.HumRemover
import app.noisecut.dsp.SpectralGateDenoiser

/**
 * Rantai olah lengkap:
 *
 *   mic ─┬─► HPF ─► buang dengung ─► notch feedback ─► peredam spektral ─► keluar
 *        └─► telinga agen (SceneAnalyzer) ─► NoiseAgent ─► setelan rantai di atas
 *
 * Bypass tetap menjalankan semuanya (agen terus belajar) dan mengeluarkan suara mentah
 * yang ditunda sama persis, jadi A/B adil tanpa loncatan waktu.
 */
class Pipeline(val sampleRate: Int, val agent: NoiseAgent) : Denoiser {
    val denoiser = SpectralGateDenoiser(sampleRate)
    override val hopSize = denoiser.hopSize
    val latencySamples = denoiser.latencySamples
    private val hpf = Biquad()
    private val hum = HumRemover(sampleRate)
    val feedback = FeedbackSuppressor(sampleRate, denoiser.binHz, denoiser.framesPerSec)
    private val analyzer = SceneAnalyzer(sampleRate, denoiser)

    @Volatile var bypass = false
    private val work = FloatArray(hopSize)
    private val dry = FloatArray(hopSize)
    private val out = FloatArray(hopSize)
    private var current: ProcessConfig? = null
    private var seenVersion = -1

    init { apply(agent.configNow()) }

    private fun apply(c: ProcessConfig) {
        if (c == current) return
        if (c.hpfHz > 0f) { if (hpf.freq != c.hpfHz || !hpf.active) hpf.highPass(sampleRate, c.hpfHz) } else hpf.bypass()
        hum.configure(c.humOn, c.mainsHz, c.humHarmonics)
        feedback.enabled = c.feedbackOn
        denoiser.params = c.dsp
        current = c
    }

    override fun reset() {
        denoiser.reset(); feedback.reset(); hpf.reset(); dry.fill(0f)
    }

    override fun process(hop: FloatArray): FloatArray {
        // Bypass keras: jangan jalankan DSP/agen sama sekali. Ini memisahkan
        // masalah jalur I/O dari masalah algoritma dan mencegah DSP membebani audio.
        if (bypass) {
            System.arraycopy(dry, 0, out, 0, hopSize)
            System.arraycopy(hop, 0, dry, 0, hopSize)
            return out
        }

        val v = agent.version
        if (v != seenVersion) { seenVersion = v; apply(agent.configNow()) }

        System.arraycopy(hop, 0, work, 0, hopSize)
        hpf.processBlock(work)
        hum.process(work)
        feedback.process(work)
        denoiser.holdNoise = analyzer.voicedRecently
        val wet = denoiser.process(work)
        feedback.analyze(denoiser.power)
        analyzer.analyze(hop)?.let { f ->
            apply(agent.decide(f, feedback.events, feedback.activeFreqs.size))
        }

        // Keluaran denoiser tertunda tepat 1 hop dari masukannya.
        System.arraycopy(wet, 0, out, 0, hopSize)
        System.arraycopy(hop, 0, dry, 0, hopSize)
        return out
    }
}
