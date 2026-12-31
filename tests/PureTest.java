package id.kuka.kamera;
import java.nio.file.*; import java.util.*;
public class PureTest {
    static void ok(boolean b, String s) { if (!b) throw new AssertionError(s); }
    public static void main(String[] a) throws Exception {
        for (int n : new int[]{1, 14, 20, 40, 58, 80, 100, 120, 150, 180, 210}) {
            StringBuilder t = new StringBuilder("https://192.168.1.50:8443/#"); Random r = new Random(n); while (t.length() < n) t.append((char) ('a' + r.nextInt(26))); t.setLength(n);
            boolean[][] m = Qr.encode(t.toString()); int s = 4, q = 4, w = (m.length + 2 * q) * s; StringBuilder p = new StringBuilder("P1\n" + w + " " + w + "\n");
            for (int y = 0; y < w; y++) { for (int x = 0; x < w; x++) { int i = y / s - q, j = x / s - q; p.append(i >= 0 && j >= 0 && i < m.length && j < m.length && m[i][j] ? "1 " : "0 "); } p.append('\n'); }
            Files.writeString(Path.of(a[0], n + ".pbm"), p); Files.writeString(Path.of(a[0], n + ".txt"), t);
        }
        // Rotasi dan flip: pojok kiri atas layar harus mengambil pojok gambar yang benar
        Object[][] c = {{0, false, false, 0f, 0f}, {90, false, false, 0f, 1f}, {180, false, false, 1f, 1f}, {270, false, false, 1f, 0f}, {0, true, false, 1f, 0f}, {0, false, true, 0f, 1f}, {90, true, false, 0f, 0f}};
        for (Object[] x : c) { Look l = new Look(); l.rotate = (int) x[0]; l.flipH = (boolean) x[1]; l.flipV = (boolean) x[2]; float[] m = l.map(); ok(m[4] == (float) x[3] && m[5] == (float) x[4], Arrays.toString(x) + Arrays.toString(m)); }
        AutoPilot p = new AutoPilot(); for (int i = 0; i < 60; i++) ok(p.step(30, 30, 29, 0, null) == AutoPilot.Move.STAY, "lancar"); ok(p.settled(), "stabil");
        p.reset(); for (int i = 0; i < 60; i++) ok(p.step(30, 12, 12, 0, null) == AutoPilot.Move.STAY, "gelap bukan alasan turun");
        p.reset(); int n = 0; while (p.step(30, 30, 14, 0, null) == AutoPilot.Move.STAY) n++; ok(n == 5, "lambat " + n);
        p.reset(); n = 0; while (p.step(30, 0, 0, 0, null) == AutoPilot.Move.STAY) n++; ok(n == 3, "diam " + n);
        p.reset(); for (int i = 0; i < 40; i++) ok(p.step(30, 30, i % 5 == 0 ? 10 : 30, 0, null) == AutoPilot.Move.STAY, "sesekali tersendat");
        List<Mode> w = new ArrayList<>(); int[][] v = {{1920,1080,60},{1920,1080,30},{1920,1080,15},{2560,1440,30},{2560,1440,15},{2560,1920,30},{2560,1920,15}};
        for (int[] x : v) w.add(new Mode(w.size(), 0, x[0], x[1], x[2]));
        w.add(new Mode(w.size(), 1, 640, 480, 30)); w.add(new Mode(w.size(), 1, 2560, 1440, 2));
        List<Mode> l = Mode.candidates(w, "auto", "auto"); ok(l.toString().equals("[2560 × 1440, 30 FPS, 1920 × 1080, 60 FPS, 1920 × 1080, 30 FPS]"), l.toString());
        Mode b = Mode.below(l, l.get(0)); ok(b.toString().equals("1920 × 1080, 30 FPS"), "turun " + b); ok(Mode.below(l, b) == null, "dasar");
        l = Mode.candidates(w, "auto", "60"); ok(l.size() == 1 && l.get(0).height == 1080, l.toString());
        l = Mode.candidates(w, "2560x1920", "auto"); ok(l.get(0).height == 1920 && l.get(0).rate() == 30, l.toString());
        l = Mode.candidates(w, "2560x1440", "60"); ok(l.get(0).height == 1440, l.toString());
        List<Mode> all = Mode.candidates(w, "auto", "auto");
        ok(Mode.atMost(all, 1088, 30).get(0).toString().equals("1920 × 1080, 30 FPS"), "rekam MP4"); ok(Mode.atMost(all, 720, 30).get(0).toString().equals("1920 × 1080, 30 FPS"), "tanpa 720p pakai yang terkecil");
        ok(Mode.atMost(Mode.phone(), 720, 30).get(0).toString().equals("1280 × 720, 30 FPS"), "jendela kecil");
        p.reset(); n = 0; while (p.step(30, 30, 30, 0, "panas") == AutoPilot.Move.STAY) n++; ok(n == 3 && p.why.equals("panas"), "tekanan");
        System.out.println("PURE LULUS");
    }
}
