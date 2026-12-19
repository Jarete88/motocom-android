package es.motocom.app;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Jitter buffer por compañero + mezcla en tramas de 20 ms (320 muestras a 16 kHz).
 * Lo alimenta el hilo de red y lo vacía el hilo de reproducción.
 */
public final class PeerMixer {
    public static final int FRAME = 320;
    private static final int PRIME = 3;      // 60 ms de precarga tras un silencio
    private static final int MAX_Q = 15;     // 300 ms máx.: si la red trae ráfagas, se recorta

    private static final class Peer {
        final ArrayDeque<short[]> q = new ArrayDeque<>();
        boolean primed;
        long lastRx;
    }

    private final Map<Integer, Peer> peers = new HashMap<>();
    private final float[] acc = new float[FRAME];
    private volatile float gain = 1.5f;

    public void setGain(float g) { gain = g; }

    /** Añade audio decodificado de un compañero (cualquier longitud múltiplo de 320). id 0 = sonidos locales. */
    public synchronized void push(int id, short[] pcm) {
        Peer p = peers.get(id);
        if (p == null) { p = new Peer(); peers.put(id, p); }
        for (int o = 0; o + FRAME <= pcm.length; o += FRAME) {
            short[] f = new short[FRAME];
            System.arraycopy(pcm, o, f, 0, FRAME);
            p.q.addLast(f);
        }
        while (p.q.size() > MAX_Q) p.q.pollFirst();
        if (!p.primed && (p.q.size() >= PRIME || id == 0)) p.primed = true;
        p.lastRx = System.currentTimeMillis();
        notifyAll();
    }

    public synchronized void drop(int id) { peers.remove(id); }
    public synchronized void clear() { peers.clear(); notifyAll(); }

    /** ¿Hay algo listo para sonar? */
    public synchronized boolean hasAudio() {
        for (Peer p : peers.values()) if (p.primed && !p.q.isEmpty()) return true;
        return false;
    }

    /** Espera hasta que llegue audio o pase el tiempo. */
    public synchronized void awaitData(long ms) throws InterruptedException {
        if (!hasAudio()) wait(ms);
    }

    /** ¿Ha hablado este compañero en los últimos ms? (para el indicador en pantalla) */
    public synchronized boolean talkedWithin(int id, long ms) {
        Peer p = peers.get(id);
        return p != null && System.currentTimeMillis() - p.lastRx < ms;
    }

    /** Mezcla la siguiente trama en out. Devuelve false si no había nada. */
    public synchronized boolean mix(short[] out) {
        java.util.Arrays.fill(acc, 0f);
        boolean any = false;
        Iterator<Peer> it = peers.values().iterator();
        while (it.hasNext()) {
            Peer p = it.next();
            if (!p.primed) continue;
            short[] f = p.q.pollFirst();
            if (f == null) { p.primed = false; continue; }
            for (int i = 0; i < FRAME; i++) acc[i] += f[i];
            any = true;
        }
        float g = gain;
        for (int i = 0; i < FRAME; i++) {
            float v = acc[i] * g;
            out[i] = (short) (v > 32767f ? 32767 : (v < -32768f ? -32768 : v));
        }
        return any;
    }

    /** Tono corto para avisos (entra/sale compañero, conexión). */
    public static short[] tone(int... freqs) {
        int per = 2400; // 150 ms
        short[] out = new short[((freqs.length * per + FRAME - 1) / FRAME) * FRAME];
        for (int k = 0; k < freqs.length; k++) {
            for (int i = 0; i < 1920; i++) { // 120 ms de tono + 30 ms de pausa
                double env = Math.min(1.0, Math.min(i / 160.0, (1920 - i) / 320.0));
                out[k * per + i] = (short) (5000 * env * Math.sin(2 * Math.PI * freqs[k] * i / 16000.0));
            }
        }
        return out;
    }
}
