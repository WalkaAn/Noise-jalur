package app.noisecut.agent

import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Agen pengambil keputusan (berjalan di HP, tanpa internet).
 *
 * Siklus tiap ±0,5 detik: DENGAR (ciri dari [SceneAnalyzer]) → NILAI (jenis suara & jenis bising)
 * → TIMBANG (harus konsisten beberapa kali dulu, tidak boleh bolak-balik) → BERTINDAK (menyusun
 * setelan lewat [Recipes]) → LAPOR (alasan keputusannya ditulis untuk pengguna).
 *
 * Ini agen berbasis aturan + statistik sinyal, bukan jaringan saraf. Slot model jaringan saraf
 * (RNNoise/DeepFilterNet) tetap tersedia lewat antarmuka Denoiser.
 */
class NoiseAgent {
    @Volatile var workflow: Workflow = Workflow.AUTO
        set(v) { field = v; version++ }
    @Volatile var strengthMul = 1f
        set(v) { field = v; version++ }
    @Volatile var floorMul = 1f
        set(v) { field = v; version++ }
    /** Naik setiap ada perubahan dari pengguna; Pipeline memakainya untuk menyetel ulang seketika. */
    @Volatile var version = 0
        private set

    @Volatile var status = "Agen menunggu suara…"
        private set
    @Volatile var detail = ""
        private set
    @Volatile var lastFeatures: SceneAnalyzer.Features? = null
        private set

    private val logLines = ArrayDeque<String>()
    fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

    private class Axis<T>(var committed: T) {
        var cand: T = committed
        var count = 0
        var changedAt = -1e9f
        fun update(c: T, t: Float, confirm: Int, dwell: Float): Boolean {
            if (c == committed) { cand = c; count = 0; return false }
            if (c == cand) count++ else { cand = c; count = 1 }
            if (count >= confirm && t - changedAt >= dwell) { committed = c; changedAt = t; count = 0; return true }
            return false
        }
    }

    private val voice = Axis(VoiceKind.NONE)
    private val noise = Axis(NoiseKind.QUIET)
    private val hum = Axis(false)
    private var mainsHz = 50f
    private var lastVoiceAt = -1e9f
    private var lastVoiceKind = VoiceKind.NONE
    private var t = 0f
    private var feedbackEvents = 0
    private var notchCount = 0

    val voiceKind get() = voice.committed
    val noiseKind get() = noise.committed
    val humOn get() = hum.committed

    fun reset() {
        voice.committed = VoiceKind.NONE; noise.committed = NoiseKind.QUIET; hum.committed = false
        t = 0f; lastVoiceAt = -1e9f; status = "Agen menunggu suara…"; detail = ""
        synchronized(logLines) { logLines.clear() }
    }

    /** Dipanggil Pipeline tiap jendela analisis. Mengembalikan setelan yang harus dipakai. */
    fun decide(f: SceneAnalyzer.Features, fbEvents: Int, notches: Int): ProcessConfig {
        t += 0.5f
        lastFeatures = f
        val prevEvents = feedbackEvents
        feedbackEvents = fbEvents; notchCount = notches

        // 1) jenis suara
        val vNow = when {
            f.voicedFraction < 0.08f -> VoiceKind.NONE
            f.avgRunSec >= 0.4f || (f.voicedFraction > 0.5f && f.pitchGlide < 0.35f) -> VoiceKind.SINGING
            else -> VoiceKind.SPEECH
        }
        if (vNow != VoiceKind.NONE) { lastVoiceAt = t; lastVoiceKind = vNow }
        // penyanyi menarik napas / jeda antar bait: pelindung tetap dipegang beberapa detik
        val hold = if (lastVoiceKind == VoiceKind.SINGING) 8f else 4f
        val vCand = if (vNow == VoiceKind.NONE && t - lastVoiceAt < hold) lastVoiceKind else vNow

        // 2) jenis bising
        val nCand = when {
            f.noiseFloorDb < -62f -> NoiseKind.QUIET
            f.lowRatio > 0.55f && f.noiseStdDb > 3f -> NoiseKind.WIND
            f.noiseStdDb < 3f -> NoiseKind.STEADY
            else -> NoiseKind.CROWD
        }

        // 3) dengung listrik (histeresis: nyala > 10 dB, padam < 5 dB)
        val best = maxOf(f.hum50Db, f.hum60Db)
        val hCand = if (hum.committed) best > 5f else best > 10f
        if (hCand && !hum.committed) mainsHz = if (f.hum60Db > f.hum50Db) 60f else 50f

        if (voice.update(vCand, t, confirm = 3, dwell = 3f)) log("suara → ${voice.committed.label}" + reasonVoice(f))
        if (noise.update(nCand, t, confirm = 3, dwell = 4f)) log("bising → ${noise.committed.label}" + reasonNoise(f))
        if (hum.update(hCand, t, confirm = 2, dwell = 2f)) log(if (hum.committed) "dengung ${mainsHz.toInt()} Hz terdeteksi (${"%.0f".format(best)} dB menonjol) → dibuang" else "dengung hilang → notch dilepas")
        if (fbEvents > prevEvents) log("feedback ditangkap → notch dipasang (total $notches aktif)")

        status = buildStatus()
        detail = "lantai %.0f dBFS · naik-turun %.1f dB · bernada %.0f%% · frasa %.1f dtk%s · SNR %.0f dB".format(
            f.noiseFloorDb, f.noiseStdDb, f.voicedFraction * 100, f.avgRunSec,
            if (f.pitchHz > 0) " · nada %.0f Hz".format(f.pitchHz) else "", f.snrDb)
        return configNow()
    }

    /** Setelan sesuai keadaan sekarang (alur pilihan + keputusan agen + kenop pengguna). */
    fun configNow(): ProcessConfig {
        val w = workflow
        val base = if (w == Workflow.AUTO)
            Recipes.compose(noise.committed, voice.committed, hum = hum.committed, mainsHz = mainsHz, feedback = true)
        else Recipes.manual(w, mainsHz)
        return Recipes.withUser(base, strengthMul, floorMul)
    }

    /** Alur yang akan disarankan agen berdasarkan apa yang ia dengar. */
    fun suggestion(): Workflow = when {
        feedbackEvents > 0 && voice.committed != VoiceKind.SPEECH -> Workflow.STAGE
        voice.committed == VoiceKind.SINGING -> Workflow.SINGING
        noise.committed == NoiseKind.CROWD || noise.committed == NoiseKind.WIND -> Workflow.CROWD
        voice.committed == VoiceKind.SPEECH -> Workflow.SPEECH
        noise.committed == NoiseKind.STEADY -> Workflow.STEADY
        else -> Workflow.AUTO
    }

    private fun buildStatus(): String {
        val seen = "${voice.committed.label} · ${noise.committed.label}" +
            (if (hum.committed) " · dengung ${mainsHz.toInt()} Hz" else "")
        return if (workflow == Workflow.AUTO) {
            val c = configNow()
            "Agen: $seen\n→ HPF ${c.hpfHz.toInt()} Hz · kekuatan %.2f · sisa %.2f%s%s%s".format(
                c.dsp.strength, c.dsp.floorGain,
                if (c.dsp.tonalGuard) " · pelindung nada ON" else "",
                if (c.humOn) " · notch dengung ON" else "",
                " · anti-feedback siaga" + if (notchCount > 0) " ($notchCount notch)" else "")
        } else {
            val s = suggestion()
            "Alur manual: ${workflow.label}\nAgen mendengar: $seen" +
                if (s != workflow && s != Workflow.AUTO) "\nSaran agen: ${s.label}" else ""
        }
    }

    private fun reasonVoice(f: SceneAnalyzer.Features) = when (voice.committed) {
        VoiceKind.SINGING -> " (frasa bernada rata-rata %.1f dtk, nada %.0f Hz)".format(f.avgRunSec, f.pitchHz)
        VoiceKind.SPEECH -> " (frasa pendek %.2f dtk, bernada %.0f%%)".format(f.avgRunSec, f.voicedFraction * 100)
        VoiceKind.NONE -> ""
    }

    private fun reasonNoise(f: SceneAnalyzer.Features) =
        " (lantai %.0f dBFS, naik-turun %.1f dB, bas %.0f%%)".format(f.noiseFloorDb, f.noiseStdDb, f.lowRatio * 100)

    private fun log(s: String) {
        val time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        synchronized(logLines) {
            logLines.addFirst("$time  $s")
            while (logLines.size > 8) logLines.removeLast()
        }
    }
}
