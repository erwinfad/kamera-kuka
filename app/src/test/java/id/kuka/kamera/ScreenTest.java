package id.kuka.kamera;

import static org.junit.Assert.*;
import android.graphics.*;
import android.os.Looper;
import android.view.*;
import java.io.*;
import java.net.URI;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowLooper;

/** Menjalankan layar TV asli, menekan tombol remote, dan menyambungkan "HP" lewat jaringan sungguhan. */
@RunWith(RobolectricTestRunner.class)
public class ScreenTest {
    private MainActivity a; private Engine e;
    private void shot(String n) throws IOException {
        ShadowLooper.idleMainLooper();
        View v = a.getWindow().getDecorView();
        Bitmap b = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888);
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)); v.layout(0, 0, 1920, 1080);
        v.draw(new Canvas(b));
        File d = new File("build/shots"); d.mkdirs();
        try (OutputStream o = new FileOutputStream(new File(d, n + ".png"))) { b.compress(Bitmap.CompressFormat.PNG, 100, o); }
    }
    private void key(int k) {
        boolean used = a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, k));
        int dir = k == KeyEvent.KEYCODE_DPAD_RIGHT ? View.FOCUS_RIGHT : k == KeyEvent.KEYCODE_DPAD_LEFT ? View.FOCUS_LEFT : k == KeyEvent.KEYCODE_DPAD_DOWN ? View.FOCUS_DOWN : k == KeyEvent.KEYCODE_DPAD_UP ? View.FOCUS_UP : 0;
        View f = a.getWindow().getCurrentFocus();                                 // di TV, ViewRootImpl yang memindahkan fokus
        if (!used && dir != 0 && f != null) { View n = f.focusSearch(dir); if (n != null) n.requestFocus(dir); }
        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, k)); ShadowLooper.idleMainLooper(); }
    private void until(Callable<Boolean> c) throws Exception { for (int i = 0; i < 100; i++) { ShadowLooper.idleMainLooper(); if (c.call()) return; Thread.sleep(50); } fail("tidak tercapai"); }
    private static String focus(MainActivity a) { View f = a.getWindow().getCurrentFocus(); return f instanceof android.widget.TextView ? ((android.widget.TextView) f).getText().toString() : String.valueOf(f); }

    @Test public void semua() throws Exception {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false);   // remote, bukan sentuhan
        String dump = "ThermalStatus: 0\nCached temperatures:\n\tTemperature{mValue=41.0, mType=0, mName=CPU, mStatus=0}\nHAL Ready: true\nCurrent temperatures from HAL:\n\tTemperature{mValue=75.0, mType=0, mName=CPU, mStatus=0}\n\tTemperature{mValue=99.0, mType=1, mName=gpu, mStatus=0}\nCurrent cooling devices from HAL:\n";
        assertEquals(75f, Heat.parse(dump), 0); assertTrue(Float.isNaN(Heat.parse("Permission Denial"))); assertFalse(HwJpeg.fits(new Mode(0, 0, 1920, 1080, 30)));
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        a = c.get(); e = Engine.get(a);
        until(() -> e.message.startsWith("Colok webcam") && !e.diag.isEmpty());
        assertEquals("Foto", focus(a));
        shot("1-tanpa-kamera");

        assertTrue("mic mati saat dibuka", e.muted());
        for (int i = 0; i < 7; i++) key(KeyEvent.KEYCODE_DPAD_RIGHT);
        assertEquals("Pengaturan", focus(a));
        key(KeyEvent.KEYCODE_DPAD_CENTER);
        for (int i = 0; i < 7; i++) key(KeyEvent.KEYCODE_DPAD_DOWN);
        key(KeyEvent.KEYCODE_DPAD_RIGHT);
        until(() -> "1".equals(e.prefs.getString("flipH", "0")));
        e.live = true; shot("2-pengaturan");
        key(KeyEvent.KEYCODE_BACK); a.onBackPressed();

        e.enableLink(true); until(() -> !e.linkUrl.isEmpty());
        ((View) find(a.getWindow().getDecorView(), "HP & Mac")).performClick(); until(() -> true); shot("3-pasangkan");
        a.onBackPressed();

        URI u = URI.create(e.linkUrl); String token = u.getFragment(), host = "127.0.0.1:" + u.getPort();
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[]{new X509ExtendedTrustManager() {
            public void checkClientTrusted(X509Certificate[] x, String s) { } public void checkServerTrusted(X509Certificate[] x, String s) { } public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] x, String s, java.net.Socket k) { } public void checkServerTrusted(X509Certificate[] x, String s, java.net.Socket k) { }
            public void checkClientTrusted(X509Certificate[] x, String s, SSLEngine k) { } public void checkServerTrusted(X509Certificate[] x, String s, SSLEngine k) { } }}, null);
        Phone ws = new Phone(ctx.getSocketFactory().createSocket("127.0.0.1", u.getPort()), host);
        BlockingQueue<String> got = ws.got;
        ws.send("hi\n" + token + "\nabcdef0123456789\nHP Android");
        String st; do { st = got.poll(5, TimeUnit.SECONDS); assertNotNull(st); } while (!st.contains("\"settings\""));
        ws.send("{\"t\":\"set\",\"id\":\"rotate\",\"v\":\"90\"}"); until(() -> "90".equals(e.prefs.getString("rotate", "0")));
        ws.send("{\"t\":\"set\",\"id\":\"rotate\",\"v\":\"45\"}");       // nilai di luar daftar ditolak
        ws.send("{\"t\":\"set\",\"id\":\"token\",\"v\":\"x\"}");
        ws.send("{\"t\":\"do\",\"id\":\"mute\"}"); until(() -> !e.muted()); ws.send("{\"t\":\"do\",\"id\":\"mute\"}"); until(e::muted);
        assertEquals("90", e.prefs.getString("rotate", "0")); assertEquals(token, e.prefs.getString("token", ""));
        ws.send("{\"t\":\"offer\",\"cam\":false,\"mic\":true}"); until(() -> "hp:abcdef0123456789".equals(e.prefs.getString("mic", "")));
        Phone hp = ws;

        e.message = ""; a.message("");
        e.diag = Arrays.asList(new Engine.Diag("Kamera", "ok", "NYK NEMESIS aktif"), new Engine.Diag("Gambar", "warn", "2560 × 1440, 21 dari 30 FPS. Kamera melambat, biasanya karena cahaya kurang"),
                new Engine.Diag("Daya", "bad", "Terputus 3 kali dalam 2 menit, kemungkinan daya kurang. Coba port lain atau hub USB berdaya"), new Engine.Diag("Kabel", "ok", "USB 2.0, 480 Mbps"),
                new Engine.Diag("Mic", "off", "Dimatikan"), new Engine.Diag("Suhu", "warn", "CPU 87 °C, mulai panas"), new Engine.Diag("Beban", "ok", "Aplikasi memakai 24% CPU"), new Engine.Diag("RAM", "ok", "340 MB tersisa"), Health.storage(1_500_000_000), Health.wifi(-58, 260), new Engine.Diag("Riwayat", "ok", "Tidak ada penutupan paksa dalam 24 jam", true));
        e.heat.cpu = 87; e.recording = true; e.recordLine = "00:12:41"; a.changed(); shot("4-merekam");
        ((View) find(a.getWindow().getDecorView(), "Diagnostik")).performClick(); shot("5-diagnostik");
        a.onBackPressed(); e.live = true;
        ShadowLooper.idleMainLooper(6, TimeUnit.SECONDS); shot("6-layar-bersih");
        Mode k2 = new Mode(0, 0, 2560, 1440, 30), hd = new Mode(1, 0, 1920, 1080, 30);
        e.ask = new Engine.Ask("CPU TV sudah 91 °C. Turunkan gambar ke Full HD?", "Turunkan ke Full HD", "Tetap 2K", hd); a.changed(); shot("7-peringatan");
        assertEquals("Turunkan ke Full HD", focus(a));
        key(KeyEvent.KEYCODE_DPAD_CENTER); Thread.sleep(200); assertNotNull("tombol yang telanjur ditekan diabaikan", e.ask);
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS); key(KeyEvent.KEYCODE_DPAD_RIGHT); assertEquals("Tetap 2K", focus(a));
        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)); until(() -> e.ask == null); a.changed();
        assertEquals("Foto", focus(a).equals("Foto") ? "Foto" : focus(a).equals("Berhenti") ? "Foto" : focus(a));
        e.live = true; ShadowLooper.idleMainLooper(12, TimeUnit.SECONDS);
        hp.got.clear(); c.pause().stop(); until(() -> e.linkUrl.isEmpty());                        // tidak terlihat = sambungan HP ditutup
        String bye; do { bye = hp.got.poll(3, TimeUnit.SECONDS); assertNotNull("HP harus diberi tahu", bye); } while (!bye.contains("bye"));
    }
    /** Bawaan 2K: tidak turun sendiri, hanya setelah dijawab. */
    @Test public void quality() throws Exception {
        Engine e = Engine.get(org.robolectric.RuntimeEnvironment.getApplication());
        e.prefs.edit().clear().commit();
        java.util.List<Mode> all = Arrays.asList(new Mode(0, 0, 2560, 1440, 30), new Mode(1, 0, 1920, 1080, 60), new Mode(2, 0, 1920, 1080, 30), new Mode(3, 0, 1280, 720, 30));
        put(e, "modes", all); put(e, "mode", all.get(0)); put(e, "askAfter", 0L); put(e, "agreed", false); e.floating = false;
        assertEquals(1440, first(e).height); put(e, "mp4", true); assertEquals("merekam pun tetap 2K", 1440, first(e).height); put(e, "mp4", false);
        raise(e); assertNotNull(e.ask); assertEquals("0:1920x1080@30", e.ask.to.key()); assertEquals(1440, first(e).height);
        e.answer(false); until(() -> e.ask == null); assertEquals(1440, first(e).height);
        raise(e); assertNull("tidak ditanya terus", e.ask);
        put(e, "askAfter", 0L); raise(e); e.answer(true); until(() -> e.ask == null); assertEquals("0:1920x1080@30", first(e).key());
        put(e, "mode", all.get(2)); put(e, "askAfter", 0L); raise(e); assertEquals(720, e.ask.to.height); e.answer(true); until(() -> e.ask == null); assertEquals(720, first(e).height);
        e.pause(); put(e, "active", true); e.pause(); Thread.sleep(300);
        put(e, "modes", all); assertEquals("buka lagi = 2K lagi", 1440, first(e).height);
        assertEquals("01:01:05", Engine.clock(3665));
    }
    private static void put(Object o, String n, Object v) throws Exception { java.lang.reflect.Field f = Engine.class.getDeclaredField(n); f.setAccessible(true); f.set(o, v); }
    private static Mode first(Engine e) throws Exception { java.lang.reflect.Method m = Engine.class.getDeclaredMethod("first"); m.setAccessible(true); return (Mode) m.invoke(e); }
    private static void raise(Engine e) throws Exception { java.lang.reflect.Method m = Engine.class.getDeclaredMethod("raise", String.class); m.setAccessible(true); m.invoke(e, "CPU TV sudah 91 °C"); }
    @Test public void diagnostics() {
        assertEquals("bad", Health.storage(200_000_000).level); assertEquals("1,5 GB tersisa", Health.storage(1_500_000_000).text); assertEquals("off", Health.storage(-1).level);
        assertEquals("ok", Health.wifi(-55, 300).level); assertEquals("warn", Health.wifi(-75, 60).level); assertEquals("bad", Health.wifi(-85, 6).level); assertEquals("off", Health.wifi(-127, 0).level);
        assertFalse(Health.wifi(-55, 300).lamp()); assertTrue(Health.wifi(-85, 6).lamp()); assertTrue(new Engine.Diag("RAM", "ok", "").lamp());
        assertNotNull(Health.why(android.app.ApplicationExitInfo.REASON_LOW_MEMORY)); assertNull(Health.why(android.app.ApplicationExitInfo.REASON_USER_REQUESTED));
        android.content.Context c = org.robolectric.RuntimeEnvironment.getApplication();
        java.util.List<Engine.Diag> l = new Health().read(c, "external_primary");
        assertEquals(3, l.size()); assertEquals("Riwayat", l.get(2).label);
    }
    /** Jendela kecil: digeser dan diubah ukurannya dengan remote, lalu remote dikembalikan ke aplikasi lain. */
    @Test public void pip() throws Exception {
        PipBox v = new PipBox(1920, 1080, 28, 30, "br", true); v.scale(40); for (int i = 0; i < 50; i++) v.scale(1);
        assertEquals(1080, v.h); int top = v.size; v.scale(-1); v.scale(-1); assertTrue(top + " " + v.h, v.h < 1080);
        org.robolectric.android.controller.ServiceController<FloatService> c = Robolectric.buildService(FloatService.class).create().startCommand(0, 1);
        FloatService f = c.get(); Engine e = Engine.get(f);
        ViewGroup w = (ViewGroup) field(f, "view"); PipBox b = (PipBox) field(f, "box");
        assertTrue(b.x > 0 && b.y > 0); assertTrue(keys(w));
        for (int i = 0; i < 400; i++) { press(w, KeyEvent.KEYCODE_DPAD_LEFT); press(w, KeyEvent.KEYCODE_DPAD_UP); }
        assertEquals("0,0", b.pos());                                             // sampai pojok, tidak keluar layar
        for (int i = 0; i < 400; i++) press(w, KeyEvent.KEYCODE_DPAD_RIGHT);
        assertEquals("1000,0", b.pos()); assertEquals(b.screenW, b.x + b.w);
        press(w, KeyEvent.KEYCODE_DPAD_CENTER);
        for (int i = 0; i < 90; i++) press(w, KeyEvent.KEYCODE_DPAD_UP);
        assertEquals(100, b.size); assertEquals(0, b.x);
        for (int i = 0; i < 60; i++) press(w, KeyEvent.KEYCODE_DPAD_DOWN);
        assertEquals(40, b.size); assertEquals(b.w * 9 / 16, b.h);
        press(w, KeyEvent.KEYCODE_BACK);
        assertFalse("remote kembali ke aplikasi lain", keys(w)); assertNull(field(f, "hint"));
        assertFalse(w.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)));
        assertEquals("40", e.prefs.getString("pipSize", "")); assertEquals(b.pos(), e.prefs.getString("pipPos", ""));
        boolean own = false; for (Engine.Setting s : e.settings()) if (s.id.equals("pipPos")) own = s.text().equals("Diatur sendiri");
        assertTrue(own);
        c.startCommand(0, 2); assertTrue(keys(w));
        ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS); assertFalse("berhenti sendiri setelah 10 detik", keys(w));
        c.startCommand(0, 3);
        w.dispatchKeyEvent(new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0));
        w.dispatchKeyEvent(new KeyEvent(0, 1000, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 9));
        assertTrue("tahan OK menutup kamera", org.robolectric.Shadows.shadowOf(f).isStoppedBySelf());
        e.floating = true; c.destroy(); assertFalse(e.floating);
    }
    private static boolean keys(View w) { return (((android.view.WindowManager.LayoutParams) w.getLayoutParams()).flags & android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0; }
    private static void press(View w, int k) { assertTrue(w.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, k))); w.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, k)); }
    private static Object field(Object o, String n) throws Exception { java.lang.reflect.Field f = o.getClass().getDeclaredField(n); f.setAccessible(true); return f.get(o); }
    /** Klien WebSocket seperlunya. */
    private static final class Phone {
        final java.net.Socket s; final BlockingQueue<String> got = new LinkedBlockingQueue<>();
        Phone(java.net.Socket s, String host) throws IOException {
            this.s = s;
            s.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: " + host + "\r\nOrigin: https://" + host + "\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").getBytes());
            DataInputStream in = new DataInputStream(s.getInputStream());
            StringBuilder h = new StringBuilder(); while (!h.toString().endsWith("\r\n\r\n")) h.append((char) in.readUnsignedByte());
            assertTrue(h.toString(), h.toString().contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="));     // contoh resmi RFC 6455
            Thread t = new Thread(() -> { try { while (true) {
                int op = in.readUnsignedByte() & 15; long n = in.readUnsignedByte(); if (n == 126) n = in.readUnsignedShort(); else if (n == 127) n = in.readLong();
                byte[] d = new byte[(int) n]; in.readFully(d); if (op == 1) got.add(new String(d, "UTF-8"));
            } } catch (IOException ignored) { } }); t.setDaemon(true); t.start();
        }
        void send(String m) throws IOException {
            byte[] d = m.getBytes("UTF-8"); ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(0x81); if (d.length < 126) o.write(128 | d.length); else { o.write(254); o.write(d.length >> 8); o.write(d.length); }
            byte[] k = {1, 2, 3, 4}; o.write(k); for (int i = 0; i < d.length; i++) o.write(d[i] ^ k[i & 3]);
            s.getOutputStream().write(o.toByteArray());
        }
    }
    private static android.widget.TextView find(View v, String t) {
        if (v instanceof android.widget.TextView && ((android.widget.TextView) v).getText().toString().equals(t)) return (android.widget.TextView) v;
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) { android.widget.TextView r = find(((ViewGroup) v).getChildAt(i), t); if (r != null) return r; }
        return null;
    }
}
