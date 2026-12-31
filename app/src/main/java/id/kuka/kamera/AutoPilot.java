package id.kuka.kamera;

/** Menentukan kapan kualitas perlu diturunkan satu tingkat. Dipanggil sekali per detik. */
final class AutoPilot {
    enum Move { STAY, DOWN }
    private int age, bad, silent, stable;
    String why = "";

    void reset() { age = bad = silent = stable = 0; }
    boolean settled() { return stable >= 8; }

    /** target: FPS yang diminta; received/shown/broken: laju per detik; pressure: alasan TV kewalahan (RAM, panas) atau null. */
    Move step(double target, int received, int shown, int broken, String pressure) {
        age++;
        if (pressure != null && age > 3) { why = pressure; return Move.DOWN; }
        silent = received == 0 ? silent + 1 : 0;
        if (silent >= 4) { why = "kamera tidak mengirim gambar"; return Move.DOWN; }
        if (age <= 3 || received == 0) return Move.STAY;               // masa pemanasan
        boolean damaged = broken > Math.max(2, received / 10);
        // FPS kamera turun sendiri saat gelap itu wajar; yang dihitung adalah gambar yang gagal ditampilkan.
        boolean slow = shown < Math.min(received, target) * 0.8;
        if (damaged || slow) { bad = Math.min(4, bad + 1); stable = 0; } else { bad = Math.max(0, bad - 1); stable++; }
        if (bad >= 3) { why = damaged ? "data kamera banyak yang rusak" : "TV tidak sanggup mengejar"; return Move.DOWN; }
        return Move.STAY;
    }
}
