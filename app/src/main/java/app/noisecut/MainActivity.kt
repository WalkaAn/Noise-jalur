package app.noisecut

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.*
import app.noisecut.agent.NoiseAgent
import app.noisecut.agent.Workflow
import app.noisecut.audio.AudioEngine
import kotlin.math.log10

class MainActivity : Activity() {
    private val agent = NoiseAgent()
    private lateinit var engine: AudioEngine
    private lateinit var meter: TextView
    private lateinit var latency: TextView
    private lateinit var warn: TextView
    private lateinit var agentStatus: TextView
    private lateinit var agentDetail: TextView
    private lateinit var agentLog: TextView
    private lateinit var toggle: ToggleButton
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var lvIn = 0f
    @Volatile private var lvOut = 0f

    private fun db(x: Float) = 20 * log10(x.coerceAtLeast(1e-5f))
    private val prefs by lazy { getSharedPreferences("noisecut", MODE_PRIVATE) }

    private val poll = object : Runnable {
        override fun run() {
            meter.text = "masuk %.0f dB  →  keluar %.0f dB".format(db(lvIn), db(lvOut))
            latency.text = if (engine.latencyMs > 0) "Perkiraan jeda olah: %.0f ms (+ jeda mic/DAC bawaan HP)\n%s".format(engine.latencyMs, engine.info) else ""
            engine.lastError?.let { latency.text = "Galat: $it" }
            warn.visibility = if (engine.bluetoothOutput()) View.VISIBLE else View.GONE
            agentStatus.text = agent.status
            agentDetail.text = agent.detail
            agentLog.text = agent.logText()
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        engine = AudioEngine(this, agent) { i, o -> lvIn = i; lvOut = o }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad * 2) }
        fun label(t: String, size: Float = 14f, bold: Boolean = false) = TextView(this).apply {
            text = t; textSize = size; if (bold) setTypeface(typeface, Typeface.BOLD); setPadding(0, pad / 2, 0, pad / 4)
        }

        col.addView(label("NoiseCut", 24f, true))
        toggle = ToggleButton(this).apply { textOn = "Berhenti"; textOff = "Mulai (pakai headset kabel!)"; isChecked = false }
        val bypass = CheckBox(this).apply { text = "Bypass (dengar suara asli, A/B)" }
        meter = label("siap", 18f)
        latency = label("", 12f)
        warn = label("⚠ Keluaran lewat Bluetooth: jeda tambahan 150–300 ms dari Bluetooth itu sendiri. Pakai headset kabel untuk monitor real-time.", 13f).apply {
            setTextColor(Color.rgb(200, 60, 30)); visibility = View.GONE
        }
        col.addView(toggle); col.addView(bypass); col.addView(meter); col.addView(latency); col.addView(warn)

        // ---- alur kerja ----
        col.addView(label("Alur kerja", 16f, true))
        val desc = label("", 13f)
        val group = RadioGroup(this)
        val saved = Workflow.values().getOrNull(prefs.getInt("workflow", 0)) ?: Workflow.AUTO
        Workflow.values().forEach { w ->
            group.addView(RadioButton(this).apply { text = w.label; id = View.generateViewId(); tag = w; isChecked = w == saved })
        }
        agent.workflow = saved; desc.text = saved.desc
        group.setOnCheckedChangeListener { g, id ->
            val w = g.findViewById<RadioButton>(id).tag as Workflow
            agent.workflow = w; desc.text = w.desc
            prefs.edit().putInt("workflow", w.ordinal).apply()
        }
        col.addView(group); col.addView(desc)

        // ---- agen ----
        col.addView(label("Agen AI", 16f, true))
        agentStatus = label(agent.status, 14f, true)
        agentDetail = label("", 12f)
        agentLog = label("", 12f).apply { typeface = Typeface.MONOSPACE }
        col.addView(agentStatus); col.addView(agentDetail)
        col.addView(label("Catatan keputusan:", 12f)); col.addView(agentLog)

        // ---- kenop pengguna ----
        fun slider(title: String, init: Int, set: (Float) -> Unit): View {
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val t = label("", 14f)
            box.addView(t)
            box.addView(SeekBar(this).apply {
                max = 200; progress = init
                val upd = { p: Int -> t.text = "$title: $p%"; set(p / 100f) }
                upd(init)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) { upd(p) }
                    override fun onStartTrackingTouch(s: SeekBar) {}
                    override fun onStopTrackingTouch(s: SeekBar) {}
                })
            })
            return box
        }
        col.addView(label("Kenop (dikalikan ke setelan alur/agen)", 16f, true))
        col.addView(slider("Kekuatan peredam", 100) { agent.strengthMul = it })
        col.addView(slider("Sisa bising (floor)", 100) { agent.floorMul = it.coerceAtLeast(0.05f) })
        col.addView(label("Diam ±¼ detik setelah Mulai agar bising awal terpelajari.", 12f))

        setContentView(ScrollView(this).apply { addView(col) })

        bypass.setOnCheckedChangeListener { _, c -> engine.bypass = c }
        toggle.setOnCheckedChangeListener { _, on ->
            if (!on) engine.stop()
            else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { agent.reset(); engine.start() }
            else { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); toggle.isChecked = false }
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (code == 1 && res.firstOrNull() == PackageManager.PERMISSION_GRANTED) toggle.isChecked = true
    }

    override fun onResume() { super.onResume(); ui.post(poll) }
    override fun onPause() { ui.removeCallbacks(poll); super.onPause() }
    override fun onStop() { engine.stop(); toggle.isChecked = false; super.onStop() }
}
