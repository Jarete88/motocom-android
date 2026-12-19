package es.motocom.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Enrutado al casco y "ducking" de Spotify.
 *
 * - Micro del casco: el único modo estándar de usar el micro de un intercom Bluetooth
 *   (Sena, Cardo, Freedconn, Lexin, Midland…) es el perfil manos libres (HFP/SCO), igual
 *   que una llamada. Funciona con cualquier marca que se empareje con el móvil.
 * - Ducking: cuando suena un compañero pedimos foco de audio "transitorio con ducking":
 *   Android baja Spotify (o la app de música que sea) y, al soltar el foco tras el
 *   silencio, la devuelve sola a su volumen anterior.
 */
class AudioRouter(ctx: Context, private val useHelmetMic: Boolean) {
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private var focus: AudioFocusRequest? = null
    @Volatile private var ducking = false
    @Volatile private var active = false

    /** Atributos de nuestras voces: como llamada (casco) o como guía de navegación (modo música). */
    val attributes: AudioAttributes = if (useHelmetMic)
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    else
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    private val deviceCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            // El casco se ha (re)conectado: volvemos a enrutar
            if (active && useHelmetMic && added.any { isBt(it) }) main.postDelayed({ routeToHelmet() }, 1500)
        }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (active && removed.any { isBt(it) }) { IntercomState.btMicActive = false; IntercomState.changed() }
        }
    }

    private fun isBt(d: AudioDeviceInfo) = d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        (Build.VERSION.SDK_INT >= 31 && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    fun start() {
        active = true
        am.registerAudioDeviceCallback(deviceCb, main)
        if (useHelmetMic) {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            routeToHelmet()
        }
    }

    @Suppress("DEPRECATION")
    fun routeToHelmet() {
        if (!active || !useHelmetMic) return
        var ok = false
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val devs = am.availableCommunicationDevices
                val dev = devs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                    ?: devs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (dev != null) ok = am.setCommunicationDevice(dev)
            } else {
                if (am.isBluetoothScoAvailableOffCall) {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                    ok = true
                }
            }
        } catch (e: Exception) {
            Log.w("MotoCom", "No se pudo enrutar al casco", e)
        }
        IntercomState.btMicActive = ok
        IntercomState.changed()
    }

    /** Llamar cuando empieza a sonar alguien: baja Spotify. */
    fun duck() {
        if (ducking) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(AudioManager.OnAudioFocusChangeListener { }, main)
            .build()
        focus = req
        ducking = am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    /** Llamar tras el silencio: Spotify recupera su volumen anterior. */
    fun unduck() {
        if (!ducking) return
        focus?.let { am.abandonAudioFocusRequest(it) }
        focus = null
        ducking = false
    }

    @Suppress("DEPRECATION")
    fun stop() {
        active = false
        unduck()
        try { am.unregisterAudioDeviceCallback(deviceCb) } catch (_: Exception) {}
        if (useHelmetMic) {
            try {
                if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
                else {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                }
            } catch (_: Exception) {}
            am.mode = AudioManager.MODE_NORMAL
        }
        IntercomState.btMicActive = false
    }
}
