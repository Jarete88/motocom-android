package es.motocom.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var name: EditText
    private lateinit var room: EditText
    private lateinit var server: EditText
    private lateinit var key: EditText
    private lateinit var connect: Button
    private lateinit var mute: Button
    private lateinit var live: View
    private lateinit var meter: ProgressBar
    private lateinit var tx: TextView
    private lateinit var peersBox: LinearLayout
    private lateinit var helmet: Switch
    private lateinit var battery: Button

    private val ui = Handler(Looper.getMainLooper())
    private val listener: () -> Unit = { render() }
    private val ticker = object : Runnable {
        override fun run() { renderTalking(); ui.postDelayed(this, 200) }
    }
    private val peerDots = HashMap<Int, TextView>()
    private var lastSig: String? = null

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        status = findViewById(R.id.status)
        name = findViewById(R.id.name)
        room = findViewById(R.id.room)
        server = findViewById(R.id.server)
        key = findViewById(R.id.key)
        connect = findViewById(R.id.connect)
        mute = findViewById(R.id.mute)
        live = findViewById(R.id.live)
        meter = findViewById(R.id.meter)
        tx = findViewById(R.id.tx)
        peersBox = findViewById(R.id.peers)
        helmet = findViewById(R.id.helmet)
        battery = findViewById(R.id.battery)

        name.setText(prefs.name)
        room.setText(prefs.room)
        server.setText(prefs.server)
        key.setText(prefs.accessKey)
        helmet.isChecked = prefs.useHelmetMic

        findViewById<Button>(R.id.gen).setOnClickListener {
            val abc = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            room.setText((1..5).map { abc.random() }.joinToString(""))
        }

        val sens = findViewById<SeekBar>(R.id.sens)
        sens.progress = prefs.sensitivity - 5
        sens.setOnSeekBarChangeListener(seek { v ->
            prefs.sensitivity = v + 5; IntercomState.sensitivity = (v + 5).toFloat()
        })
        val vol = findViewById<SeekBar>(R.id.vol)
        vol.progress = prefs.volume - 5
        vol.setOnSeekBarChangeListener(seek { v ->
            prefs.volume = v + 5; IntercomState.mixer?.setGain((v + 5) / 10f)
        })
        helmet.setOnCheckedChangeListener { _, c -> prefs.useHelmetMic = c }

        connect.setOnClickListener {
            if (IntercomState.running) IntercomService.stop(this) else tryStart()
        }
        mute.setOnClickListener { IntercomService.toggleMute(this) }
        findViewById<Button>(R.id.share).setOnClickListener { share() }
        battery.setOnClickListener { askBattery() }

    }

    override fun onStart() {
        super.onStart()
        IntercomState.addListener(listener)
        ui.post(ticker)
        render()
    }

    override fun onStop() {
        IntercomState.removeListener(listener)
        ui.removeCallbacks(ticker)
        super.onStop()
    }

    // ---------------------------------------------------------------- arranque

    private fun saveFields(): Boolean {
        val r = room.text.toString().uppercase().filter { it.isLetterOrDigit() }
        if (r.length < 3) { toast("Pon un código de sala de al menos 3 letras o números"); return false }
        if (Prefs.wsUrl(server.text.toString()) == null) { toast("Pon la dirección del servidor"); return false }
        prefs.name = name.text.toString().trim()
        prefs.room = r
        prefs.server = server.text.toString().trim()
        prefs.accessKey = key.text.toString().trim()
        room.setText(r)
        return true
    }

    private fun tryStart() {
        if (!saveFields()) return
        val need = mutableListOf<String>()
        if (!granted(Manifest.permission.RECORD_AUDIO)) need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) need += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT)) need += Manifest.permission.BLUETOOTH_CONNECT
        if (need.isNotEmpty()) { requestPermissions(need.toTypedArray(), 1); return }
        IntercomService.start(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (granted(Manifest.permission.RECORD_AUDIO)) IntercomService.start(this)
        else toast("Sin permiso de micrófono no puedo hablar con el grupo")
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Ya está permitido. En Samsung revisa también Batería > Apps sin restricciones.")
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun share() {
        val r = prefs.room
        val web = Prefs.webUrl(prefs.server, r) ?: ""
        val text = "🏍️ Intercom MotoCom\nSala: $r\n\nAndroid: app MotoCom, servidor ${prefs.server} y código $r\niPhone: abre en Safari $web"
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text), "Invitar al grupo"))
    }

    // ---------------------------------------------------------------- pantalla

    private fun render() {
        val s = IntercomState
        status.text = s.status + if (s.running && s.btMicActive) " · casco BT" else ""
        status.setTextColor(getColor(if (s.connected) R.color.ok else if (s.running) R.color.accent else R.color.dim))
        connect.text = if (s.running) "Desconectar" else "Conectar"
        connect.backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(if (s.running) R.color.bad else R.color.accent))
        live.visibility = if (s.running) View.VISIBLE else View.GONE
        for (v in listOf(name, room, server, key, helmet)) v.isEnabled = !s.running
        mute.text = if (s.muted) "Activar micro" else "Silenciar micro"
        mute.backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(if (s.muted) R.color.bad else R.color.sec))
        meter.progress = ((s.micLevelDb + 60f) * 1.8f).toInt().coerceIn(0, 100)
        tx.text = when {
            s.muted -> "Micro silenciado"
            s.transmitting -> "Transmitiendo"
            else -> "Micrófono escuchando"
        }
        tx.setTextColor(getColor(if (s.transmitting && !s.muted) R.color.ok else R.color.dim))
        val pm = getSystemService(PowerManager::class.java)
        battery.visibility = if (pm.isIgnoringBatteryOptimizations(packageName)) View.GONE else View.VISIBLE

        val sig = s.peers.joinToString("|") { "${it.id}:${it.name}:${it.muted}" }
        if (sig != lastSig) {
            lastSig = sig
            peersBox.removeAllViews(); peerDots.clear()
            if (s.peers.isEmpty()) peersBox.addView(row("Esperando compañeros…", Color.GRAY))
            for (p in s.peers) {
                val tv = row("●  " + p.name + if (p.muted) "  (micro silenciado)" else "", getColor(R.color.txt))
                peerDots[p.id] = tv
                peersBox.addView(tv)
            }
        }
    }

    private fun renderTalking() {
        for ((id, tv) in peerDots) tv.setTextColor(getColor(if (IntercomState.isTalking(id)) R.color.ok else R.color.txt))
    }

    private fun row(t: String, c: Int) = TextView(this).apply {
        text = t; setTextColor(c); textSize = 19f; setPadding(8, 14, 8, 14)
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun seek(f: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar, v: Int, fromUser: Boolean) { if (fromUser) f(v) }
        override fun onStartTrackingTouch(sb: SeekBar) {}
        override fun onStopTrackingTouch(sb: SeekBar) {}
    }
}
