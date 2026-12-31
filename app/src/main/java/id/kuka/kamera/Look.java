package id.kuka.kamera;

/** Flip, rotasi, dan pencahayaan. Koordinat 0..1 dengan titik asal kiri atas. */
final class Look {
    int rotate; boolean flipH, flipV;
    /** Pencahayaan: pengali, gamma, kontras, kecerahan. */
    float gain = 1, gamma = 1, contrast = 1, bright = 0;

    boolean plain() { return rotate == 0 && !flipH && !flipV && gain == 1 && gamma == 1 && contrast == 1 && bright == 0; }
    boolean sideways() { return rotate % 180 != 0; }

    /** Layar (x,y) ke gambar: u = m0*x + m1*y + m4, v = m2*x + m3*y + m5. */
    float[] map() {
        float[] r;
        switch (rotate) {
            case 90: r = new float[]{0, 1, -1, 0, 0, 1}; break;
            case 180: r = new float[]{-1, 0, 0, -1, 1, 1}; break;
            case 270: r = new float[]{0, -1, 1, 0, 1, 0}; break;
            default: r = new float[]{1, 0, 0, 1, 0, 0};
        }
        if (flipH) { r[4] += r[0]; r[5] += r[2]; r[0] = -r[0]; r[2] = -r[2]; }
        if (flipV) { r[4] += r[1]; r[5] += r[3]; r[1] = -r[1]; r[3] = -r[3]; }
        return r;
    }
}
