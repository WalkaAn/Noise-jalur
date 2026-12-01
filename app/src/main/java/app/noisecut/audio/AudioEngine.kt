package app.noisecut.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import app.noisecut.agent.NoiseAgent
import kotlin.math.sqrt

/**
 * Mic → Pipeline → headphone, dengan jeda serendah mungkin.
 *
 * Penyebab delay di versi lama dan perbaikannya:
 *  1. 16 kHz bukan rate asli HP → Android menolak jalur cepat (FAST track) dan me-resample.
 *     Sekarang memakai rate asli HP (biasanya 48 kHz).
 *  2. Buffer keluar ±128 ms dan selalu penuh karena write memblokir.
 *     Sekarang buffer dipangkas ke hop + 1 burst, dan baru dibesarkan sedikit bila terjadi underrun.
 *  3. Tumpukan masukan tidak pernah dibuang setelah HP tersendat → delay makin lama makin panjang.
 *     Sekarang kelebihan masukan dibuang supaya jeda kembali pendek.
 *  4. Alokasi array tiap blok + kiriman UI 60×/detik → jeda GC. Sekarang tanpa alokasi, UI ±15×/detik.
 *  5. Thread memakai prioritas URGENT_AUDIO; sumber mic VOICE_PERFORMANCE (khusus live/karaoke).
 *
 * PAKAI HEADSET KABEL. Headset Bluetooth menambah jeda 150–300 ms yang tidak bisa dihapus aplikasi.
 */
class AudioEngine(
    private val ctx: Context,
    val agent: NoiseAgent,
    private val onLevels: (inRms: Float, outRms: Float) -> Unit
) {
    @Volatile var bypass = false
    @Volatile var info = ""
        private set
    @Volatile var latencyMs = 0f
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile private var running = false
    private var thread: Thread? = null

    /** True bila keluaran suara sekarang lewat Bluetooth (jeda besar). */
    fun bluetoothOutput(): Boolean {
        val am = ctx.getSystemService(AudioManager::class.java)
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
    }

    fun start() {
        if (running) return
        running = true; lastError = null
        thread = Thread({
            try { loop() } catch (t: Throwable) { lastError = t.message ?: t.javaClass.simpleName }
            running = false
        }, "noisecut-audio").also { it.start() }
    }

    fun stop() { running = false; thread?.join(800); thread = null }

    @SuppressLint("MissingPermission")
    private fun openRecord(rate: Int, bytes: Int): Pair<AudioRecord, String> {
        // Prioritaskan sumber yang tidak menerapkan pemrosesan voice-call.
        // VOICE_PERFORMANCE pada sebagian firmware dapat menghasilkan level sangat kecil
        // atau terputus walau AudioRecord berstatus INITIALIZED.
        val sources = arrayListOf(
            MediaRecorder.AudioSource.MIC to "MIC",
            MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED",
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION"
        )
        for ((src, name) in sources) {
            val r = try {
                AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bytes)
            } catch (e: Exception) { null }
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) return r to name
            r?.release()
        }
        throw IllegalStateException("Mic tidak bisa dibuka")
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val am = ctx.getSystemService(AudioManager::class.java)
        val rate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        val burst = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull()?.takeIf { it > 0 } ?: 192

        val pipe = Pipeline(rate, agent)
        val hop = pipe.hopSize

        val minRec = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val (rec, srcName) = openRecord(rate, maxOf(minRec, hop * 2 * 4))

        val minPlay = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(minPlay, (hop + burst) * 2 * 2))
            .build()

        // buffer keluar: sekecil mungkin (hop + 1 burst), dibesarkan per burst bila underrun
        var outFrames = ((hop + burst + burst - 1) / burst) * burst
        outFrames = track.setBufferSizeInFrames(outFrames).let { if (it > 0) it else outFrames }
        val maxOutFrames = outFrames + burst * 6
        var underruns = track.underrunCount

        // cincin masukan: menampung, dan membuang kelebihan bila tertinggal
        val ring = ShortArray(hop * 16)
        var rHead = 0; var rCount = 0
        val chunk = ShortArray(hop * 4)
        val maxBacklog = hop * 2 + burst
        var dropped = 0L

        val f = FloatArray(hop); val outPcm = ShortArray(hop)
        var lvIn = 0f; var lvOut = 0f; var lvN = 0
        val uiEvery = maxOf(1, rate / hop / 15)
        var tick = 0

        pipe.bypass = bypass
        rec.startRecording()
        track.write(ShortArray(outFrames), 0, outFrames) // isi awal hening agar tidak langsung underrun
        track.play()

        try {
            while (running) {
                // 1) tunggu data (memblokir), lalu ambil semua yang sudah tersedia tanpa menunggu
                var r = rec.read(chunk, 0, minOf(burst, chunk.size))
                if (r < 0) throw IllegalStateException("AudioRecord.read error $r")
                while (r > 0) {
                    for (i in 0 until r) {
                        if (rCount < ring.size) {
                            ring[(rHead + rCount) % ring.size] = chunk[i]
                            rCount++
                        } else {
                            // Cincin penuh: timpa sampel tertua tanpa mengubah jumlah isi.
                            ring[rHead] = chunk[i]
                            rHead = (rHead + 1) % ring.size
                        }
                    }
                    r = rec.read(chunk, 0, chunk.size, AudioRecord.READ_NON_BLOCKING)
                    if (r < 0) throw IllegalStateException("AudioRecord.read non-blocking error $r")
                }
                // 2) tertinggal? buang yang terlama, sisakan secukupnya
                if (rCount > maxBacklog) {
                    val drop = rCount - hop
                    rHead = (rHead + drop) % ring.size; rCount -= drop; dropped += drop
                }
                // 3) olah per hop
                while (rCount >= hop && running) {
                    for (i in 0 until hop) { f[i] = ring[(rHead + i) % ring.size] / 32768f }
                    rHead = (rHead + hop) % ring.size; rCount -= hop
                    pipe.bypass = bypass
                    val out = pipe.process(f)
                    var si = 0f; var so = 0f
                    for (i in 0 until hop) {
                        val y = out[i].coerceIn(-1f, 1f)
                        outPcm[i] = (y * 32767f).toInt().toShort()
                        si += f[i] * f[i]; so += y * y
                    }
                    track.write(outPcm, 0, hop)
                    lvIn += si / hop; lvOut += so / hop; lvN++
                    if (++tick % uiEvery == 0) {
                        onLevels(sqrt(lvIn / lvN), sqrt(lvOut / lvN)); lvIn = 0f; lvOut = 0f; lvN = 0
                        val u = track.underrunCount
                        if (u > underruns && outFrames < maxOutFrames) {
                            outFrames = track.setBufferSizeInFrames(outFrames + burst).let { if (it > 0) it else outFrames + burst }
                        }
                        underruns = u
                        latencyMs = (pipe.latencySamples + outFrames + rCount + burst) * 1000f / rate
                        info = "%d Hz · burst %d · hop %d · mic %s · buffer keluar %d · dibuang %d".format(
                            rate, burst, hop, srcName, outFrames, dropped)
                    }
                }
            }
        } finally {
            rec.stop(); rec.release(); track.pause(); track.flush(); track.release()
        }
    }
}
