package id.kuka.kamera;

import java.util.*;

/** Satu pilihan resolusi dan FPS dari sebuah kamera. */
final class Mode {
    final int index, type, width, height; final double fps;
    Mode(int index, int type, int width, int height, double fps) { this.index = index; this.type = type; this.width = width; this.height = height; this.fps = fps; }
    String size() { return width + "x" + height; }
    int rate() { return (int) Math.round(fps); }
    String key() { return type + ":" + size() + "@" + rate(); }
    @Override public String toString() { return width + " × " + height + ", " + rate() + " FPS"; }

    /** Pilihan untuk HP dan laptop; perangkat memberi yang terdekat dengan kemampuannya. */
    static List<Mode> phone() {
        List<Mode> l = new ArrayList<>();
        int[][] m = {{2560, 1440, 30}, {1920, 1080, 60}, {1920, 1080, 30}, {1280, 720, 60}, {1280, 720, 30}, {854, 480, 30}};
        for (int[] x : m) l.add(new Mode(l.size(), 0, x[0], x[1], x[2]));
        return l;
    }

    /** Urutan yang dicoba, dari kualitas tertinggi. res dan fps bernilai "auto" atau pilihan pengguna. */
    static List<Mode> candidates(List<Mode> all, String res, String fps) {
        List<Mode> l = new ArrayList<>(all);
        if (!res.equals("auto")) keep(l, m -> m.size().equals(res));
        if (!fps.equals("auto")) keep(l, m -> String.valueOf(m.rate()).equals(fps));
        if (fps.equals("auto")) keep(l, m -> m.rate() >= 24);           // jangan pilih gambar tajam yang patah-patah
        if (res.equals("auto")) keep(l, m -> m.width * 9 == m.height * 16); // memenuhi layar TV
        l.sort((a, b) -> {
            int c = Integer.compare(b.width * b.height, a.width * a.height);
            if (c == 0) c = Integer.compare(b.rate(), a.rate());
            return c != 0 ? c : Integer.compare(a.type, b.type);
        });
        return l;
    }
    private static void keep(List<Mode> l, java.util.function.Predicate<Mode> p) {
        if (l.stream().anyMatch(p)) l.removeIf(p.negate());             // syarat yang tidak bisa dipenuhi diabaikan
    }
    double load() { return width * (double) height * fps; }
    /** Membatasi ukuran dan FPS sedekat mungkin dengan yang tersedia. */
    static List<Mode> atMost(List<Mode> l, int height, int rate) {
        List<Mode> r = new ArrayList<>(l);
        int h = Math.max(height, l.stream().mapToInt(m -> m.height).min().orElse(height));   // tidak ada yang sekecil itu: pakai yang terkecil
        keep(r, m -> m.height <= h);
        keep(r, m -> m.rate() <= rate);
        return r;
    }
    /** Tingkat berikutnya yang benar-benar lebih ringan, atau null. */
    static Mode below(List<Mode> l, Mode now) {
        double load = now.load();
        for (Mode m : l) if (m.load() < load * 0.99 && m.width * m.height <= now.width * now.height) return m;
        return null;
    }
}
