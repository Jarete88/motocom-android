package es.motocom.app

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/** Estado compartido entre el servicio y la pantalla. */
data class PeerInfo(val id: Int, val name: String, val muted: Boolean)

object IntercomState {
    @Volatile var running = false
    @Volatile var connected = false
    @Volatile var status = "Desconectado"
    @Volatile var room = ""
    @Volatile var muted = false
    @Volatile var transmitting = false
    @Volatile var micLevelDb = -90f
    @Volatile var btMicActive = false
    @Volatile var peers: List<PeerInfo> = emptyList()
    @Volatile var mixer: PeerMixer? = null
    @Volatile var sensitivity = 10f

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    fun changed() {
        if (listeners.isEmpty()) return   // sin pantalla abierta no gastamos nada
        main.post { listeners.forEach { it() } }
    }

    fun isTalking(id: Int): Boolean = mixer?.talkedWithin(id, 350) ?: false
}
