package app.noisecut.agent

import app.noisecut.dsp.SpectralGateDenoiser

/** Jenis suara utama yang terbaca. */
enum class VoiceKind(val label: String) { NONE("tanpa suara"), SPEECH("ucapan"), SINGING("nyanyian") }

/** Jenis bising yang terbaca. */
enum class NoiseKind(val label: String) {
    QUIET("sunyi"), STEADY("bising tetap"), CROWD("ramai/naik-turun"), WIND("angin/gemuruh")
}

/** Satu setelan lengkap rantai olah. */
data class ProcessConfig(
    val hpfHz: Float,
    val humOn: Boolean,
    val mainsHz: Float,
    val humHarmonics: Int,
    val feedbackOn: Boolean,
    val dsp: SpectralGateDenoiser.Params
)

/** Alur kerja yang bisa dipilih pengguna. AUTO = agen yang memilih. */
enum class Workflow(val label: String, val desc: String) {
    AUTO("Otomatis (Agen AI)", "Agen membaca suasana tiap ½ detik dan menyetel rantai olah sendiri, berpindah pelan supaya tidak terdengar meloncat."),
    SPEECH("Ucapan / Rapat", "Bicara, telepon, rekaman suara. Peredaman kuat, gain cepat menutup di sela kata."),
    SINGING("Vokal Nyanyi", "Pelindung nada aktif: harmonik yang ditahan panjang tidak dianggap bising. Peredaman lebih lembut, ekor suara dijaga."),
    STEADY("Bising Tetap", "Kipas, AC, genset, desis. Bising dipelajari pelan & dalam, plus pembuang dengung listrik 50 Hz."),
    CROWD("Keramaian / Luar Ruang", "Bising yang naik-turun (orang ramai, lalu lintas, angin). Perkiraan bising mengejar cepat, HPF lebih tinggi."),
    STAGE("Panggung (Anti-feedback)", "Mic dekat speaker. Penekan feedback aktif, peredaman tipis supaya vokal tetap hidup.")
}

/** Resep: menyusun setelan dari dua sumbu (jenis suara × jenis bising). Dipakai agen DAN alur manual. */
object Recipes {
    fun compose(
        noise: NoiseKind, voice: VoiceKind,
        hum: Boolean = false, mainsHz: Float = 50f, feedback: Boolean = false
    ): ProcessConfig {
        var p = when (noise) {
            NoiseKind.QUIET -> SpectralGateDenoiser.Params(strength = 0.7f, floorGain = 0.25f, noiseRiseDbPerSec = 0.8f, noiseFallMs = 70f, gainReleaseMs = 50f)
            NoiseKind.STEADY -> SpectralGateDenoiser.Params(strength = 1.3f, floorGain = 0.08f, noiseRiseDbPerSec = 0.6f, noiseFallMs = 90f, gainReleaseMs = 60f)
            NoiseKind.CROWD -> SpectralGateDenoiser.Params(strength = 1.0f, floorGain = 0.15f, noiseRiseDbPerSec = 3.0f, noiseFallMs = 40f, gainReleaseMs = 35f)
            NoiseKind.WIND -> SpectralGateDenoiser.Params(strength = 1.0f, floorGain = 0.15f, noiseRiseDbPerSec = 2.5f, noiseFallMs = 40f, gainReleaseMs = 35f)
        }
        var hpf = when (noise) {
            NoiseKind.QUIET -> 60f; NoiseKind.STEADY -> 70f; NoiseKind.CROWD -> 90f; NoiseKind.WIND -> 160f
        }
        when (voice) {
            VoiceKind.SINGING -> {
                p = p.copy(
                    tonalGuard = true,
                    strength = p.strength * 0.8f,
                    floorGain = maxOf(p.floorGain, 0.15f),
                    noiseRiseDbPerSec = minOf(p.noiseRiseDbPerSec, 0.5f),
                    gainAttackMs = 3f, gainReleaseMs = 80f
                )
                hpf = minOf(hpf, 120f)
            }
            VoiceKind.SPEECH -> p = p.copy(strength = p.strength * 1.1f, gainReleaseMs = minOf(p.gainReleaseMs, 35f))
            VoiceKind.NONE -> {}
        }
        return ProcessConfig(
            hpfHz = hpf, humOn = hum, mainsHz = mainsHz,
            humHarmonics = if (voice == VoiceKind.SINGING) 3 else 5,
            feedbackOn = feedback, dsp = p
        )
    }

    /** Setelan tetap untuk alur manual. */
    fun manual(w: Workflow, mainsHz: Float): ProcessConfig = when (w) {
        Workflow.SPEECH -> compose(NoiseKind.STEADY, VoiceKind.SPEECH).copy(hpfHz = 90f)
        Workflow.SINGING -> compose(NoiseKind.STEADY, VoiceKind.SINGING)
        Workflow.STEADY -> compose(NoiseKind.STEADY, VoiceKind.NONE, hum = true, mainsHz = mainsHz)
        Workflow.CROWD -> compose(NoiseKind.CROWD, VoiceKind.SPEECH)
        Workflow.STAGE -> compose(NoiseKind.QUIET, VoiceKind.SINGING, feedback = true).let { it.copy(dsp = it.dsp.copy(strength = 0.6f)) }
        Workflow.AUTO -> compose(NoiseKind.QUIET, VoiceKind.NONE, feedback = true)
    }

    /** Kenop pengguna (ala "satu kenop" Waves Clarix) diterapkan paling akhir. */
    fun withUser(c: ProcessConfig, strengthMul: Float, floorMul: Float): ProcessConfig =
        c.copy(dsp = c.dsp.copy(
            strength = (c.dsp.strength * strengthMul).coerceIn(0f, 2.5f),
            floorGain = (c.dsp.floorGain * floorMul).coerceIn(0.01f, 0.8f)
        ))
}
