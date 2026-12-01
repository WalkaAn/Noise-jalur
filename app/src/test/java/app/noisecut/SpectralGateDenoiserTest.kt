package app.noisecut

import app.noisecut.agent.NoiseAgent
import app.noisecut.agent.NoiseKind
import app.noisecut.agent.VoiceKind
import app.noisecut.agent.Workflow
import app.noisecut.audio.Pipeline
import app.noisecut.dsp.FeedbackSuppressor
import app.noisecut.dsp.SpectralGateDenoiser
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpectralGateDenoiserTest {
    private val rate = 48000
    private fun rms(a: FloatArray) = sqrt(a.map { it * it }.average()).toFloat()
    private fun db(x: Float) = 20 * log10(x + 1e-9f)

    /** Jalankan pipeline atas sinyal buatan sepanjang [sec] detik. */
    private fun run(p: Pipeline, sec: Float, gen: (Long) -> Float): FloatArray {
        val n = (sec * rate).toInt() / p.hopSize
        val out = FloatArray(n * p.hopSize)
        var t = 0L
        val hop = FloatArray(p.hopSize)
        for (b in 0 until n) {
            for (i in hop.indices) hop[i] = gen(t++)
            System.arraycopy(p.process(hop), 0, out, b * p.hopSize, p.hopSize)
        }
        return out
    }

    @Test fun reducesStationaryNoise() {
        val d = SpectralGateDenoiser(rate); val rnd = Random(1)
        var inE = 0f; var outE = 0f
        repeat(600) { i ->
            val hop = FloatArray(d.hopSize) { (rnd.nextGaussian() * 0.05).toFloat() }
            val ie = rms(hop)
            val out = d.process(hop)
            if (i > 100) { inE += ie; outE += rms(out) }
        }
        assertTrue("bising harus turun >6 dB, dapat ${db(outE / inE)}", outE < inE * 0.5f)
    }

    @Test fun latencyIsLow() {
        val d = SpectralGateDenoiser(48000)
        assertEquals(512, d.n)
        val ms = d.latencySamples * 1000f / 48000
        assertTrue("jeda DSP $ms ms", ms < 11f)
        assertEquals(512, SpectralGateDenoiser.frameSizeFor(44100))
        assertEquals(1024, SpectralGateDenoiser.frameSizeFor(96000))
    }

    private fun note(x: Double) = 0.1 * sin(2 * PI * 220 * x) + 0.05 * sin(2 * PI * 440 * x) + 0.03 * sin(2 * PI * 660 * x)

    @Test fun holdNoiseKeepsSustainedNote() {
        // 1 dtk desis saja, lalu nada 220 Hz + harmonik ditahan 12 detik
        fun level(hold: Boolean): Float {
            val d = SpectralGateDenoiser(rate, SpectralGateDenoiser.Params(noiseRiseDbPerSec = 3f))
            val rnd = Random(3); var t = 0L
            var e = 0f; var c = 0
            repeat((13 * rate) / d.hopSize) { b ->
                val hop = FloatArray(d.hopSize) {
                    val x = t++ / rate.toDouble()
                    ((if (x > 1.0) note(x) else 0.0) + rnd.nextGaussian() * 0.01).toFloat()
                }
                d.holdNoise = hold && t > rate
                val o = d.process(hop)
                if (b * d.hopSize > 11 * rate) { e += rms(o); c++ }
            }
            return e / c
        }
        val without = level(false); val with = level(true)
        println("nada setelah 10 dtk: tanpa penahan ${db(without)} dB, dengan penahan ${db(with)} dB")
        assertTrue("penahan bising harus menjaga nada", with > without * 1.2f)
    }

    @Test fun singingWorkflowKeepsNoteThroughPipeline() {
        val p = Pipeline(rate, NoiseAgent().apply { workflow = Workflow.SINGING }); val rnd = Random(4)
        val out = run(p, 13f) { t -> val x = t / rate.toDouble(); ((if (x > 1.0) note(x) else 0.0) + rnd.nextGaussian() * 0.01).toFloat() }
        val ref = FloatArray(rate) { note((12.0 * rate + it) / rate).toFloat() }
        val tail = out.copyOfRange(12 * rate - p.hopSize, 13 * rate - 2 * p.hopSize)
        val loss = db(rms(ref)) - db(rms(tail))
        println("vokal nyanyi: nada turun %.1f dB setelah 12 dtk".format(loss))
        assertTrue("nada tidak boleh turun > 3 dB, turun $loss", loss < 3f)
    }

    @Test fun bypassIsDelayedDryExactlyOneHop() {
        val p = Pipeline(rate, NoiseAgent()); p.bypass = true
        val a = FloatArray(p.hopSize) { it / 1000f }
        val first = p.process(a).copyOf()
        val second = p.process(FloatArray(p.hopSize)).copyOf()
        assertTrue(first.all { it == 0f })
        assertTrue(second.indices.all { second[it] == a[it] })
    }

    @Test fun feedbackHowlGetsNotched() {
        val d = SpectralGateDenoiser(rate)
        val fb = FeedbackSuppressor(rate, d.binHz, d.framesPerSec).apply { enabled = true }
        val rnd = Random(5); var t = 0L
        repeat((2 * rate) / d.hopSize) { b ->
            val amp = 0.02 + 0.3 * b / ((2.0 * rate) / d.hopSize) // feedback tumbuh
            val hop = FloatArray(d.hopSize) { (amp * sin(2 * PI * 2500 * (t++ / rate.toDouble())) + rnd.nextGaussian() * 0.005).toFloat() }
            fb.process(hop); d.process(hop); fb.analyze(d.power)
        }
        println("notch feedback: ${fb.activeFreqs}")
        assertTrue(fb.activeFreqs.any { abs(it - 2500f) < 60f })
    }

    @Test fun singingVoiceIsNotTreatedAsFeedback() {
        val d = SpectralGateDenoiser(rate)
        val fb = FeedbackSuppressor(rate, d.binHz, d.framesPerSec).apply { enabled = true }
        var t = 0L
        repeat((3 * rate) / d.hopSize) {
            val hop = FloatArray(d.hopSize) {
                val x = t++ / rate.toDouble()
                var s = 0.0; for (h in 1..8) s += 0.2 / h * sin(2 * PI * 330 * h * x)
                s.toFloat()
            }
            fb.process(hop); d.process(hop); fb.analyze(d.power)
        }
        assertTrue("vokal bernada tidak boleh dikira feedback: ${fb.activeFreqs}", fb.activeFreqs.isEmpty())
    }

    // ---------- agen ----------

    /** Sumber bernada dengan fase yang diakumulasi (nada boleh berubah halus). */
    private class Voice(val rate: Int) {
        var phase = 0.0
        fun next(f0: Double, on: Boolean): Double {
            phase += f0 / rate; if (phase > 1e6) phase -= 1e6
            if (!on) return 0.0
            var s = 0.0; for (h in 1..6) s += 0.15 / h * sin(2 * PI * h * phase); return s
        }
    }

    @Test fun agentDetectsHumAndSteadyNoise() {
        val agent = NoiseAgent(); val p = Pipeline(rate, agent); val rnd = Random(7)
        run(p, 8f) { t ->
            val x = t / rate.toDouble()
            (0.02 * sin(2 * PI * 50 * x) + 0.01 * sin(2 * PI * 100 * x) + 0.008 * sin(2 * PI * 150 * x) + rnd.nextGaussian() * 0.01).toFloat()
        }
        println("hum: ${agent.status} | ${agent.detail}\n${agent.logText()}")
        assertTrue(agent.humOn)
        assertEquals(NoiseKind.STEADY, agent.noiseKind)
        assertEquals(VoiceKind.NONE, agent.voiceKind)
    }

    @Test fun agentDetectsQuiet() {
        val agent = NoiseAgent(); val p = Pipeline(rate, agent); val rnd = Random(8)
        run(p, 5f) { (rnd.nextGaussian() * 0.0002).toFloat() }
        assertEquals(NoiseKind.QUIET, agent.noiseKind)
    }

    @Test fun agentDetectsSinging() {
        val agent = NoiseAgent(); val p = Pipeline(rate, agent); val rnd = Random(9)
        // frasa nyanyi 1,6 dtk dengan vibrato, jeda napas 0,3 dtk
        val vo = Voice(rate)
        run(p, 12f) { t ->
            val x = t / rate.toDouble()
            val note = if (((x / 1.9).toInt()) % 2 == 0) 220.0 else 262.0
            val v = vo.next(note * (1 + 0.015 * sin(2 * PI * 5.5 * x)), x % 1.9 < 1.6)
            (v + rnd.nextGaussian() * 0.005).toFloat()
        }
        println("nyanyi: ${agent.status} | ${agent.detail}\n${agent.logText()}")
        assertEquals(VoiceKind.SINGING, agent.voiceKind)
        assertEquals("latar desis rata = bising tetap", NoiseKind.STEADY, agent.noiseKind)
        assertTrue(agent.configNow().dsp.tonalGuard)
    }

    @Test fun agentDetectsSpeech() {
        val agent = NoiseAgent(); val p = Pipeline(rate, agent); val rnd = Random(10)
        // suku kata 0,15 dtk bernada meluncur, diselingi jeda 0,12 dtk
        val vo = Voice(rate)
        run(p, 12f) { t ->
            val x = t / rate.toDouble()
            val ph = x % 0.27
            val v = vo.next(140.0 + 120.0 * (ph / 0.15), ph < 0.15)
            (v + rnd.nextGaussian() * 0.005).toFloat()
        }
        println("ucapan: ${agent.status} | ${agent.detail}\n${agent.logText()}")
        assertEquals(VoiceKind.SPEECH, agent.voiceKind)
        assertEquals("latar desis rata = bising tetap", NoiseKind.STEADY, agent.noiseKind)
    }

    @Test fun agentDetectsFluctuatingCrowd() {
        val agent = NoiseAgent(); val p = Pipeline(rate, agent); val rnd = Random(12)
        // bising yang naik-turun acak tiap ±0,2 dtk (keramaian)
        var g = 0.01
        run(p, 10f) { t ->
            if (t % (rate / 5) == 0L) g = 0.003 + rnd.nextDouble() * 0.04
            (rnd.nextGaussian() * g).toFloat()
        }
        println("ramai: ${agent.status} | ${agent.detail}\n${agent.logText()}")
        assertEquals(NoiseKind.CROWD, agent.noiseKind)
    }

    @Test fun manualWorkflowShowsSuggestion() {
        val agent = NoiseAgent().apply { workflow = Workflow.SPEECH }
        val p = Pipeline(rate, agent); val rnd = Random(11)
        val vo = Voice(rate)
        run(p, 12f) { t ->
            val x = t / rate.toDouble()
            (vo.next(220.0, x % 1.9 < 1.6) + rnd.nextGaussian() * 0.005).toFloat()
        }
        println("manual: ${agent.status}")
        assertTrue(agent.status.contains("Saran agen"))
        assertEquals(false, agent.configNow().dsp.tonalGuard)
    }
}
