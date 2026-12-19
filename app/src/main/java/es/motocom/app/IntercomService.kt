package es.motocom.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Servicio en primer plano: micro + VAD + envío, recepción + mezcla + reproducción,
 * reconexión automática y ducking de la música. Sigue funcionando con la pantalla apagada.
 */
class IntercomService : Service() {

    companion object {
        const val ACTION_START = "es.motocom.START"
        const val ACTION_STOP = "es.motocom.STOP"
        const val ACTION_MUTE = "es.motocom.MUTE"
        private const val CHANNEL = "motocom"
        private const val NOTIF_ID = 78
        private const val TAG = "MotoCom"
        private const val RATE = 16000

        fun start(ctx: Context) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, IntercomService::class.java).setAction(ACTION_START))
        fun stop(ctx: Context) { ctx.startService(Intent(ctx, IntercomService::class.java).setAction(ACTION_STOP)) }
        fun toggleMute(ctx: Context) { ctx.startService(Intent(ctx, IntercomService::class.java).setAction(ACTION_MUTE)) }
    }

    private lateinit var prefs: Prefs
    private val sched = Executors.newSingleThreadScheduledExecutor()
    private val mixer = PeerMixer()
    private val peers = ConcurrentHashMap<Int, PeerInfo>()
    private var router: AudioRouter? = null
    private var http: OkHttpClient? = null
    @Volatile private var ws: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var fatal = false
    @Volatile private var lastRx = 0L
    @Volatile private var gen = 0          // identifica la conexión vigente
    private var wsUrl = ""
    private var retry = 0
    private var reconnectTask: ScheduledFuture<*>? = null
    private var pingTask: ScheduledFuture<*>? = null
    private var recThread: Thread? = null
    private var playThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var seq = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Intercom activo", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { shutdown(); stopSelf(); return START_NOT_STICKY }
            ACTION_MUTE -> { toggleMuteInternal(); return START_NOT_STICKY }
            ACTION_START -> startIntercom()
            else -> if (!running) { stopSelf(); return START_NOT_STICKY }
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------ arranque / parada

    private fun startIntercom() {
        if (running) return
        IntercomState.room = prefs.room
        IntercomState.status = "Arrancando…"
        if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTIF_ID, buildNotification())

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("Falta el permiso de micrófono"); return
        }
        val url = Prefs.wsUrl(prefs.server)
        if (url == null) { fail("Configura la dirección del servidor"); return }
        wsUrl = url

        running = true; fatal = false; retry = 0
        IntercomState.running = true
        IntercomState.muted = false
        IntercomState.sensitivity = prefs.sensitivity.toFloat()
        IntercomState.mixer = mixer
        mixer.setGain(prefs.volume / 10f)

        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motocom:intercom").apply {
                setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L)
            }

        router = AudioRouter(this, prefs.useHelmetMic).also { it.start() }

        http = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        playThread = Thread({ playLoop() }, "motocom-play").also { it.start() }
        recThread = Thread({ recordLoop() }, "motocom-rec").also { it.start() }
        connect()
        watchNetwork()
        pingTask = sched.scheduleWithFixedDelay(Runnable { keepAlive() }, 45, 45, TimeUnit.SECONDS)
    }

    private fun fail(msg: String) {
        IntercomState.status = msg
        IntercomState.running = false
        IntercomState.changed()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun shutdown() {
        if (!running) { stopForeground(STOP_FOREGROUND_REMOVE); return }
        running = false
        gen++
        reconnectTask?.cancel(false); pingTask?.cancel(false)
        try { ws?.close(1000, "bye") } catch (_: Exception) {}
        ws = null
        netCb?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        netCb = null
        playThread?.interrupt()
        try { recThread?.join(600); playThread?.join(600) } catch (_: InterruptedException) {}
        router?.stop(); router = null
        http?.dispatcher?.executorService?.shutdown(); http = null
        mixer.clear(); peers.clear()
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        IntercomState.running = false
        IntercomState.connected = false
        IntercomState.transmitting = false
        IntercomState.peers = emptyList()
        IntercomState.status = "Desconectado"
        IntercomState.mixer = null
        IntercomState.changed()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        shutdown()
        sched.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ red

    private fun connect() {
        if (!running || fatal) return
        setStatus(if (retry == 0) "Conectando…" else "Sin cobertura, reintentando…")
        val req = Request.Builder().url(wsUrl).build()
        val g = ++gen
        ws = http?.newWebSocket(req, Listener(g))
    }

    private inner class Listener(private val g: Int) : WebSocketListener() {
        private fun current() = g == gen

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!current()) { webSocket.cancel(); return }
            ws = webSocket
            retry = 0
            lastRx = System.currentTimeMillis()
            val j = JSONObject().put("t", "join").put("room", prefs.room).put("name", prefs.name.ifBlank { "Motero" })
                .put("client", "android")
            if (prefs.accessKey.isNotBlank()) j.put("key", prefs.accessKey)
            webSocket.send(j.toString())
            if (IntercomState.muted) webSocket.send("""{"t":"mute","muted":true}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!current()) return
            lastRx = System.currentTimeMillis()
            try { handleText(JSONObject(text)) } catch (e: Exception) { Log.w(TAG, "msg", e) }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!current()) return
            lastRx = System.currentTimeMillis()
            if (bytes.size < 8 || bytes[0].toInt() != 1) return
            val id = bytes[1].toInt() and 0xff
            val arr = bytes.toByteArray()
            mixer.push(id, ImaAdpcm.decode(arr, 4, arr.size - 4))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (current()) lost() }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w(TAG, "ws fallo: ${t.message}")
            if (current()) lost()
        }
    }

    private fun handleText(m: JSONObject) {
        when (m.optString("t")) {
            "welcome" -> {
                peers.clear()
                val arr = m.getJSONArray("peers")
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    peers[p.getInt("id")] = PeerInfo(p.getInt("id"), p.getString("name"), p.optBoolean("muted"))
                }
                IntercomState.connected = true
                beep(660, 880)
                publish()
            }
            "join" -> { val id = m.getInt("id"); peers[id] = PeerInfo(id, m.getString("name"), false); beep(880); publish() }
            "leave" -> { val id = m.getInt("id"); peers.remove(id); mixer.drop(id); beep(440); publish() }
            "mute" -> { val id = m.getInt("id"); peers[id]?.let { peers[id] = it.copy(muted = m.optBoolean("muted")) }; publish() }
            "error" -> { fatal = true; setStatus(m.optString("msg", "Error del servidor")) }
        }
    }

    private fun lost() {
        val was = IntercomState.connected
        IntercomState.connected = false
        ws = null
        peers.clear(); mixer.clear()
        if (!running || fatal) { publish(); return }
        if (was) beep(440, 330)
        val delay = minOf(10_000L, 1000L shl minOf(retry, 4))
        retry++
        setStatus("Sin cobertura, reintentando…")
        reconnectTask?.cancel(false)
        reconnectTask = sched.schedule(Runnable { connect() }, delay, TimeUnit.MILLISECONDS)
    }

    /** Si vuelve la cobertura (salida de un túnel, cambio 4G/5G) reconecta al momento. */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (running && !IntercomState.connected && !fatal && retry > 0) {
                    reconnectTask?.cancel(false)
                    sched.schedule(Runnable {
                        if (running && !IntercomState.connected) {
                            gen++; ws?.cancel(); ws = null; retry = 0; connect()
                        }
                    }, 500, TimeUnit.MILLISECONDS)
                }
            }
        }
        try {
            cm.registerNetworkCallback(NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
            netCb = cb
        } catch (e: Exception) { Log.w(TAG, "netcb", e) }
    }

    /** Ping mínimo cada 45 s: mantiene la conexión a través de la operadora y detecta cortes. */
    private fun keepAlive() {
        if (!running) return
        val w = ws ?: return
        if (IntercomState.connected && System.currentTimeMillis() - lastRx > 110_000) {
            w.cancel(); return   // onFailure -> lost() -> reconexión
        }
        w.send("""{"t":"ping"}""")
    }

    // ------------------------------------------------------------------ audio: captura

    private fun recordLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val helmet = prefs.useHelmetMic
        val src = if (helmet) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.MIC
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(src, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400))
        } catch (e: SecurityException) { setStatus("Sin permiso de micrófono"); return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { setStatus("No se pudo abrir el micrófono"); rec.release(); return }
        val ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
        val agc = if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = true } else null

        val vad = Vad(IntercomState.sensitivity)
        val enc = ImaAdpcm()
        val frame = ShortArray(PeerMixer.FRAME)
        val zero = ShortArray(PeerMixer.FRAME)
        val preroll = ArrayDeque<ShortArray>()
        var pending: ShortArray? = null
        var wasOpen = false
        var tick = 0

        fun sendPacket(a: ShortArray, b: ShortArray) {
            val w = ws ?: return
            if (!IntercomState.connected || w.queueSize() > 16_000) return
            val pcm = ShortArray(640)
            System.arraycopy(a, 0, pcm, 0, 320); System.arraycopy(b, 0, pcm, 320, 320)
            val out = ByteArray(3 + 324)
            val n = enc.encode(pcm, 640, out, 3)
            out[0] = 1; out[1] = (seq shr 8).toByte(); out[2] = seq.toByte()
            seq = (seq + 1) and 0xffff
            w.send(out.toByteString(0, 3 + n))
        }
        fun queue(f: ShortArray) {
            val p = pending
            if (p == null) pending = f else { sendPacket(p, f); pending = null }
        }

        try {
            rec.startRecording()
            while (running) {
                var got = 0
                while (got < frame.size && running) {
                    val n = rec.read(frame, got, frame.size - got)
                    if (n <= 0) { Thread.sleep(20); break }
                    got += n
                }
                if (got < frame.size) continue
                vad.setSensitivity(IntercomState.sensitivity)
                val open = vad.process(frame, frame.size) && !IntercomState.muted
                if (++tick % 5 == 0) { IntercomState.micLevelDb = vad.level(); IntercomState.changed() }
                if (!open) {
                    preroll.addLast(frame.copyOf()); if (preroll.size > 4) preroll.removeFirst()
                    pending?.let { sendPacket(it, zero); pending = null }
                    if (wasOpen) { wasOpen = false; IntercomState.transmitting = false; IntercomState.changed() }
                    continue
                }
                if (!wasOpen) {
                    wasOpen = true; IntercomState.transmitting = true; IntercomState.changed()
                    for (f in preroll) queue(f)   // no cortar la primera sílaba
                    preroll.clear()
                }
                queue(frame.copyOf())
            }
        } catch (e: Exception) {
            Log.e(TAG, "rec", e)
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            ns?.release(); agc?.release(); rec.release()
        }
    }

    // ------------------------------------------------------------------ audio: reproducción

    private fun playLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val r = router ?: return
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(r.attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min, PeerMixer.FRAME * 2 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        val buf = ShortArray(PeerMixer.FRAME)
        val silence = ShortArray(PeerMixer.FRAME)
        var playing = false
        var idle = 0
        try {
            while (running) {
                if (mixer.mix(buf)) {
                    if (!playing) { r.duck(); track.play(); playing = true }
                    idle = 0
                    track.write(buf, 0, buf.size)
                } else if (playing) {
                    // 1,2 s sin voces -> soltamos el foco y Spotify vuelve a su volumen
                    if (++idle > 60) { track.pause(); track.flush(); playing = false; r.unduck() }
                    else track.write(silence, 0, silence.size)
                } else {
                    mixer.awaitData(1000)   // en reposo: hilo dormido, sin gastar CPU
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.e(TAG, "play", e)
        } finally {
            try { track.stop() } catch (_: Exception) {}
            track.release()
            r.unduck()
        }
    }

    private fun beep(vararg f: Int) = mixer.push(0, PeerMixer.tone(*f))

    // ------------------------------------------------------------------ estado y notificación

    private fun toggleMuteInternal() {
        if (!running) return
        IntercomState.muted = !IntercomState.muted
        ws?.send("""{"t":"mute","muted":${IntercomState.muted}}""")
        beep(if (IntercomState.muted) 330 else 990)
        publish()
    }

    private fun setStatus(s: String) { IntercomState.status = s; publish() }

    private fun publish() {
        IntercomState.peers = peers.values.sortedBy { it.id }
        if (IntercomState.connected && !fatal) {
            val n = IntercomState.peers.size
            IntercomState.status = if (n == 0) "Conectado · esperando compañeros" else "Conectado · ${n + 1} en la sala"
        }
        IntercomState.changed()
        if (running) try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {}
    }

    private fun buildNotification(): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val mute = PendingIntent.getService(this, 1, Intent(this, IntercomService::class.java).setAction(ACTION_MUTE), flags)
        val stop = PendingIntent.getService(this, 2, Intent(this, IntercomService::class.java).setAction(ACTION_STOP), flags)
        val names = IntercomState.peers.joinToString(", ") { it.name }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("MotoCom · Sala ${IntercomState.room}" + if (IntercomState.muted) " · micro silenciado" else "")
            .setContentText(if (names.isNotEmpty()) "${IntercomState.status}: $names" else IntercomState.status)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, if (IntercomState.muted) "Activar micro" else "Silenciar micro", mute)
            .addAction(0, "Salir", stop)
            .build()
    }
}
