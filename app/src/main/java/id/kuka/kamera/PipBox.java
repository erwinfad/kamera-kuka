package id.kuka.kamera;

/** Letak dan ukuran jendela kecil dalam piksel. Tidak pernah keluar layar dan perbandingan sisinya selalu tetap. */
final class PipBox {
    static final int MIN = 15, MAX = 100;
    final int screenW, screenH; final boolean side;
    int size, x, y, w, h;

    /** @param pos sudut ("br", "bl", "tr", "tl") atau "x,y" dalam perseribu ruang kosong */
    PipBox(int screenW, int screenH, int margin, int size, String pos, boolean side) {
        this.screenW = screenW; this.screenH = screenH; this.side = side;
        measure(size);
        int fx = screenW - w, fy = screenH - h, c = pos.indexOf(',');
        if (c > 0) {
            try { x = Math.round(fx * Integer.parseInt(pos.substring(0, c)) / 1000f); y = Math.round(fy * Integer.parseInt(pos.substring(c + 1)) / 1000f); }
            catch (NumberFormatException e) { x = fx; y = fy; }
        } else { x = pos.endsWith("l") ? margin : fx - margin; y = pos.startsWith("t") ? margin : fy - margin; }
        move(0, 0);
    }
    private void measure(int s) {
        // Gambar tegak mentok di tinggi layar, jadi angkanya juga berhenti di situ.
        size = Math.max(MIN, Math.min(side ? (100 * screenH + screenW - 1) / screenW : MAX, s));
        int a = screenW * size / 100;
        if (side) { h = Math.min(a, screenH); w = h * 9 / 16; } else { w = Math.min(a, screenH * 16 / 9); h = w * 9 / 16; }
    }
    void move(int dx, int dy) { x = Math.max(0, Math.min(screenW - w, x + dx)); y = Math.max(0, Math.min(screenH - h, y + dy)); }
    /** Membesar atau mengecil dari titik tengahnya. */
    void scale(int by) {
        int cx = x + w / 2, cy = y + h / 2;
        measure(size + by);
        x = cx - w / 2; y = cy - h / 2; move(0, 0);
    }
    String pos() { return part(x, screenW - w) + "," + part(y, screenH - h); }
    private static int part(int v, int free) { return free <= 0 ? 500 : Math.round(v * 1000f / free); }
}
