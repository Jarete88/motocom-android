package es.motocom.app;

/**
 * Códec IMA ADPCM idéntico al del cliente web (server/public/codec.js).
 * Paquete: [pred int16 LE][index u8][0][nibbles, muestra par = nibble bajo].
 */
public final class ImaAdpcm {
    private static final int[] STEP = {7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767};
    private static final int[] IDX = {-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8};

    private int encPred = 0, encIdx = 0;

    private static int clamp16(int v) { return v > 32767 ? 32767 : (v < -32768 ? -32768 : v); }

    /** Codifica pcm[0..n) en out a partir de outOff. Devuelve bytes escritos (4 + n/2). */
    public int encode(short[] pcm, int n, byte[] out, int outOff) {
        int pred = encPred, idx = encIdx;
        out[outOff] = (byte) (pred & 0xff);
        out[outOff + 1] = (byte) ((pred >> 8) & 0xff);
        out[outOff + 2] = (byte) idx;
        out[outOff + 3] = 0;
        for (int i = 0; i < n; i++) {
            int step = STEP[idx];
            int diff = pcm[i] - pred;
            int code = 0;
            if (diff < 0) { code = 8; diff = -diff; }
            int delta = step >> 3;
            if (diff >= step) { code |= 4; diff -= step; delta += step; }
            if (diff >= (step >> 1)) { code |= 2; diff -= step >> 1; delta += step >> 1; }
            if (diff >= (step >> 2)) { code |= 1; delta += step >> 2; }
            pred = clamp16((code & 8) != 0 ? pred - delta : pred + delta);
            idx += IDX[code];
            if (idx < 0) idx = 0; else if (idx > 88) idx = 88;
            int bi = outOff + 4 + (i >> 1);
            if ((i & 1) != 0) out[bi] = (byte) ((out[bi] & 0x0f) | (code << 4));
            else out[bi] = (byte) code;
        }
        encPred = pred; encIdx = idx;
        return 4 + (n >> 1);
    }

    /** Decodifica buf[off..off+len) a short[] (2 muestras por byte de datos). */
    public static short[] decode(byte[] buf, int off, int len) {
        int pred = (short) ((buf[off] & 0xff) | ((buf[off + 1] & 0xff) << 8));
        int idx = buf[off + 2] & 0xff;
        if (idx > 88) idx = 88;
        int nbytes = len - 4;
        if (nbytes <= 0) return new short[0];
        short[] out = new short[nbytes * 2];
        for (int i = 0; i < out.length; i++) {
            int b = buf[off + 4 + (i >> 1)] & 0xff;
            int code = (i & 1) != 0 ? (b >> 4) : (b & 15);
            int step = STEP[idx];
            int delta = step >> 3;
            if ((code & 4) != 0) delta += step;
            if ((code & 2) != 0) delta += step >> 1;
            if ((code & 1) != 0) delta += step >> 2;
            pred = clamp16((code & 8) != 0 ? pred - delta : pred + delta);
            idx += IDX[code];
            if (idx < 0) idx = 0; else if (idx > 88) idx = 88;
            out[i] = (short) pred;
        }
        return out;
    }
}
