package es.motocom.app

import android.content.Context
import android.net.Uri

class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("motocom", Context.MODE_PRIVATE)

    var name: String
        get() = p.getString("name", "") ?: ""
        set(v) = p.edit().putString("name", v).apply()
    var room: String
        get() = p.getString("room", "") ?: ""
        set(v) = p.edit().putString("room", v).apply()
    var server: String
        get() = p.getString("server", "motocom.onrender.com") ?: "motocom.onrender.com"
        set(v) = p.edit().putString("server", v).apply()
    var accessKey: String
        get() = p.getString("key", "") ?: ""
        set(v) = p.edit().putString("key", v).apply()
    var useHelmetMic: Boolean
        get() = p.getBoolean("helmetMic", true)
        set(v) = p.edit().putBoolean("helmetMic", v).apply()
    var sensitivity: Int
        get() = p.getInt("sens", 10)
        set(v) = p.edit().putInt("sens", v).apply()
    /** Volumen de voces en décimas: 15 = x1.5 */
    var volume: Int
        get() = p.getInt("vol", 15)
        set(v) = p.edit().putInt("vol", v).apply()

    companion object {
        /** Acepta "midominio.com", "https://midominio.com", "wss://…/ws", "192.168.1.10:8080" … */
        fun wsUrl(server: String): String? {
            var s = server.trim().trimEnd('/')
            if (s.isEmpty()) return null
            s = when {
                s.startsWith("wss://") || s.startsWith("ws://") -> s
                s.startsWith("https://") -> "wss://" + s.removePrefix("https://")
                s.startsWith("http://") -> "ws://" + s.removePrefix("http://")
                // IP o puerto explícito sin esquema: probablemente un PC en casa sin TLS
                s.matches(Regex("^[0-9.]+(:\\d+)?(/.*)?$")) || s.contains(":") -> "ws://$s"
                else -> "wss://$s"
            }
            if (!s.endsWith("/ws")) s += "/ws"
            return try { Uri.parse(s); s } catch (e: Exception) { null }
        }

        /** Enlace web para que los iPhone entren en la sala. */
        fun webUrl(server: String, room: String): String? {
            val ws = wsUrl(server) ?: return null
            val http = ws.replaceFirst("wss://", "https://").replaceFirst("ws://", "http://").removeSuffix("/ws")
            return "$http/?sala=$room"
        }
    }
}
