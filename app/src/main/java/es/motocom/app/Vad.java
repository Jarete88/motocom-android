package es.motocom.app;

/**
 * Detector de voz idéntico al del cliente web (codec.js, clase Vad).
 * Suelo de ruido = mínimo de los últimos 2 s; abre con 40 ms de voz y mantiene 600 ms.
 */
public final class Vad {
    private volatile float sens;
    private final float[] win = new float[100];
    private int wi = 0;
    private boolean init = false;
    private float floor = -60f;
    private boolean open = false;
    private int run = 0, hang = 0;
    private volatile float level = -90f;

    public Vad(float sensitivityDb) { this.sens = sensitivityDb; }
    public void setSensitivity(float db) { sens = db; }
    public float level() { return level; }
    public boolean isOpen() { return open; }

    public boolean process(short[] frame, int n) {
        double sum = 0;
        for (int i = 0; i < n; i++) sum += (double) frame[i] * frame[i];
        double rms = Math.sqrt(sum / n) / 32768.0;
        float db = rms > 0 ? (float) (20 * Math.log10(rms)) : -100f;
        if (db < -90f) db = -90f;
        level = db;
        if (!init) { java.util.Arrays.fill(win, db); init = true; }
        win[wi] = db; wi = (wi + 1) % win.length;
        float mn = 0f;
        for (float v : win) if (v < mn) mn = v;
        floor = mn < -75f ? -75f : mn;
        boolean speech = db > floor + sens && db > -55f;
        if (speech) {
            run++;
            if (run >= 2) { open = true; hang = 30; }
        } else {
            run = 0;
            if (open && --hang <= 0) open = false;
        }
        return open;
    }
}
