package id.kuka.kamera;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.PendingIntent;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.hardware.usb.*;
import android.media.*;
import android.net.wifi.WifiManager;
import android.os.*;
import android.util.Log;
import android.view.Surface;
import java.io.*;
import java.security.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Otak aplikasi: memilih kamera, menjaga kualitas otomatis, merekam, dan melayani remote dari HP/laptop. */
@SuppressLint("StaticFieldLeak")
final class Engine implements Link.Events {
    static final String TAG = "KameraKUKA", ACTION_PERMIT = "id.kuka.kamera.USB_PERMIT", AUTO = "auto";
    private static final long CAP_MIN = 180_000, CAP_MAX = 1_800_000;
    private static final long MAX_AVI = 1900L << 20, MAX_MP4 = 3900L << 20;   // aman untuk FAT32 dan pemutar lama

    interface Ui { void changed(); void toast(String s); void message(String s); void pip(); void close(); }
    static final class Setting {
        final String id, label, value; final List<String[]> options = new ArrayList<>(); boolean locked;
        Setting(String id, String label, String value) { this.id = id; this.label = label; this.value = value; }
        Setting add(String v, String l) { options.add(new String[]{v, l}); return this; }
        String text() { for (String[] o : options) if (o[0].equals(value)) return o[1]; return options.isEmpty() ? "" : options.get(0)[1]; }
        boolean has(String v) { for (String[] o : options) if (o[0].equals(v)) return true; return false; }
    }
    /** extra: di bilah bawah hanya muncul bila ada masalah. */
    static final class Diag {
        final String label, level, text; final boolean extra;
        Diag(String a, String b, String c) { this(a, b, c, false); }
        Diag(String a, String b, String c, boolean x) { label = a; level = b; text = c; extra = x; }
        boolean lamp() { return !extra || level.equals("warn") || level.equals("bad"); }
    }
    private final Health health = new Health();

    private static Engine instance;
    static synchronized Engine get(Context c) { if (instance == null) instance = new Engine(c.getApplicationContext()); return instance; }

    final SharedPreferences prefs;
    private final Context app;
    private final UsbManager usb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService work = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "mesin"));
    volatile Ui ui;
    /** Benar selama kamera tampil di jendela kecil di atas aplikasi lain. */
    volatile boolean floating;
    volatile boolean live, recording;
    volatile String message = "", recordLine = "";
    volatile List<Diag> diag = Collections.emptyList();
    volatile String linkUrl = "", linkProblem = "";

    // Hanya disentuh dari thread "mesin".
    private Renderer renderer; private Cam cam; private HwJpeg jpeg; private Recorder recorder; private volatile Sound sound;
    private volatile Remote remote; private volatile String soundPeer;
    private Surface surface; private Object surfaceOwner;
    private boolean active;
    private volatile String openKey = "";
    private volatile Mode mode;
    private volatile List<Mode> modes = Collections.emptyList();
    private final AutoPilot pilot = new AutoPilot();
    private int lastShown, retries, lastRx, lastBad; private long lastTry; private String asked = "";
    private final ArrayDeque<Long> drops = new ArrayDeque<>();
    private final Set<String> reconnecting = new HashSet<>();
    private Link link; private List<String> linkIps = Collections.emptyList();
    private WifiManager.WifiLock wifi;
    private String trouble = "";
    final Heat heat; private int load; private long lastCpu;
    private double capLoad; private long capUntil, capWait = CAP_MIN, lastTick;   // batas sementara setelah Auto turun

    private Engine(Context c) {
        app = c;
        heat = new Heat(c);
        prefs = c.getSharedPreferences("setelan", Context.MODE_PRIVATE);
        usb = c.getSystemService(UsbManager.class);
        String crashed = prefs.getString("trying", null);
        if (crashed != null) prefs.edit().remove("trying").putString("crash", crashed).putLong("crashAt", System.currentTimeMillis()).commit();
        IntentFilter f = new IntentFilter(ACTION_PERMIT);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        c.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) {
                boolean out = UsbManager.ACTION_USB_DEVICE_DETACHED.equals(i.getAction());
                boolean denied = ACTION_PERMIT.equals(i.getAction()) && !i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                UsbDevice d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
                run(() -> {
                    if (denied) { say("Izin webcam ditolak. Tekan OK untuk mencoba lagi."); return; }
                    if (out) {
                        asked = "";
                        if (d != null && d.getDeviceName().equals(lastDevice)) dropped();
                        if (cam != null && cam.device.equals(d)) { closeSource(); say("Webcam dicabut. Colok lagi untuk melanjutkan."); }
                    } else work.schedule(guard(() -> { retries = 0; openSource(); }), 700, TimeUnit.MILLISECONDS);
                    refresh();
                });
            }
        }, f, Context.RECEIVER_NOT_EXPORTED);
        work.scheduleWithFixedDelay(guard(this::tick), 1, 1, TimeUnit.SECONDS);
    }

    private Runnable guard(Runnable r) {
        return () -> { try { r.run(); } catch (Throwable e) { Log.e(TAG, "mesin", e); if (e instanceof OutOfMemoryError) { closeSource(); say("RAM TV penuh. Tekan OK untuk membuka lagi."); } } };
    }
    private void run(Runnable r) { work.execute(guard(r)); }
    private void refresh() { main.post(() -> { if (ui != null) ui.changed(); }); }
    private void toast(String s) {
        main.post(() -> { if (ui != null) ui.toast(s); });
        Link l = link;
        if (l != null) l.broadcast(json("t", "note", "text", s).toString());
    }
    private void say(String s) { message = s; main.post(() -> { if (ui != null) { ui.message(s); ui.changed(); } }); }
    private static String text(Throwable e) { return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(); }
    private static JSONObject json(Object... kv) {
        try { JSONObject o = new JSONObject(); for (int i = 0; i < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]); return o; }
        catch (JSONException e) { throw new IllegalArgumentException(e); }
    }
    private boolean granted(String p) { return app.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
    private String pref(String k, String d) { return prefs.getString(k, d); }

    // ------------------------------------------------------------ layar dan siklus hidup
    void attach(Object owner, Surface s) { run(() -> { surfaceOwner = owner; surface = s; if (renderer != null) renderer.setScreen(s); start(); adapt(); }); }
    /** Menunggu sampai layar benar-benar dilepas, karena Surface akan segera dihancurkan. */
    void detach(Object owner) {
        Future<?> f = work.submit(guard(() -> { if (surfaceOwner != owner) return; surfaceOwner = null; surface = null; if (renderer != null) renderer.setScreen(null); }));
        try { f.get(4, TimeUnit.SECONDS); } catch (Exception e) { Log.w(TAG, e); }
    }
    void resume() { run(() -> { active = true; retries = 0; start(); }); }
    /** Aplikasi tidak lagi terlihat: kamera, mic, rekaman, dan sambungan HP semuanya ditutup. */
    void pause() { pause(false); }
    /** Galeri ditinggal lewat Home: uptime, mic, dan persetujuan resolusi kembali ke awal. */
    void endSession() { run(() -> { if (!active) reset(); }); }
    private void reset() { micOn = autoMic = false; ask = null; agreed = slow = false; askAfter = upSince = 0; capLoad = 0; capUntil = 0; }
    /** @param session benar saat membuka galeri: kamera dan mic tetap ditutup, tapi hitungan dan pilihan sesi dilanjutkan sesudahnya */
    void pause(boolean session) {
        Sound s = sound;
        if (s != null) s.setMuted(true);                              // mic ditutup seketika, tidak menunggu rekaman selesai ditulis
        run(() -> {
            if (!active) return;
            active = false;
            closeSource(); stopRecording();
            if (!session) reset();                                    // buka lagi = kualitas terbaik, mic mati
            if (link != null && !link.peers().isEmpty()) {            // HP dan Mac juga mematikan kamera dan mic-nya
                link.broadcast("{\"t\":\"bye\"}");
                SystemClock.sleep(200);
            }
            stopLink();
            Log.i(TAG, "ditutup: kamera " + (cam == null) + ", mic " + (sound == null) + ", sambungan " + (link == null));
            if (renderer != null) { renderer.finish(); renderer = null; }
        });
    }
    private void start() {
        if (!active) return;
        if (renderer == null || renderer.dead) {
            renderer = new Renderer(() -> run(this::lost));
            renderer.look = look();
            renderer.start();
            if (surface != null) renderer.setScreen(surface);
        }
        if (prefs.getBoolean("link", false)) startLink();
        openSource();
        new Thread(Recorder.Mp4::codecs, "codec").start();              // siap sebelum tombol rekam ditekan
    }
    void retry() { run(() -> { asked = ""; retries = 0; start(); }); }

    // ------------------------------------------------------------ sumber kamera
    private static String usbKey(UsbDevice d) { return "usb:" + d.getVendorId() + ":" + d.getProductId() + ":" + d.getDeviceName(); }
    private static String usbName(UsbDevice d) { String n = d.getProductName(); return n == null || n.trim().isEmpty() ? "Webcam USB" : n.trim(); }
    private UsbDevice findUsb(String key) {
        List<UsbDevice> all = webcams();
        for (UsbDevice d : all) if (usbKey(d).equals(key)) return d;
        String[] k = key.split(":");                                  // nama port berubah setiap dicolok ulang
        for (UsbDevice d : all) if (k.length > 2 && k[1].equals("" + d.getVendorId()) && k[2].equals("" + d.getProductId())) return d;
        return null;
    }
    private List<UsbDevice> webcams() { return Cam.list(usb); }

    private void openSource() {
        if (!active || cam != null || remote != null || renderer == null) return;
        String want = pref("source", AUTO);
        if (want.startsWith("hp:")) {
            Link.Peer p = link == null ? null : link.peer(want.substring(3));
            if (p != null && p.cam) openRemote(p);
            else say("Menunggu kamera " + pref("name:" + want, "HP") + ". Buka halaman Kamera KUKA di perangkat itu, atau pilih kamera lain di Pengaturan.");
            return;
        }
        UsbDevice d = null;
        if (want.startsWith("usb:")) d = findUsb(want);
        List<UsbDevice> all = webcams();
        if (d == null && !all.isEmpty()) d = all.get(0);
        if (d == null) {
            if (link != null) for (Link.Peer p : link.peers()) if (p.cam) { openRemote(p); return; }
            say("Colok webcam ke port USB TV, atau tekan \"HP & Mac\" untuk memakai kamera HP.");
            return;
        }
        if (!granted(Manifest.permission.CAMERA)) { say("Aplikasi butuh izin Kamera untuk membuka webcam."); return; }
        if (!usb.hasPermission(d)) {
            say("Izinkan akses webcam di layar yang muncul, lalu tekan OK.");
            if (asked.equals(usbKey(d))) return;
            asked = usbKey(d);
            usb.requestPermission(d, PendingIntent.getBroadcast(app, 0, new Intent(ACTION_PERMIT).setPackage(app.getPackageName()), PendingIntent.FLAG_MUTABLE));
            return;
        }
        say("Membuka webcam…");
        try {
            cam = new Cam(usb, d);
            modes = cam.modes;
            openKey = usbKey(d); lastDevice = d.getDeviceName();
            begin(first());
        } catch (Exception e) { closeSource(); say(text(e) + "\nTekan OK untuk mencoba lagi."); }
    }
    private void openRemote(Link.Peer p) {
        modes = Mode.phone();
        openKey = "hp:" + p.id;
        prefs.edit().putString("name:" + openKey, p.name).apply();
        Mode m = first();
        mode = m;
        Remote r = new Remote(p);
        remote = r;
        renderer.setInput(null, r);
        order(p, true, m);
        pilot.reset(); lastShown = 0; live = true;
        if (upSince == 0) upSince = SystemClock.elapsedRealtime();
        say("");
        lowLatencyWifi(true);
    }
    private void order(Link.Peer p, boolean on, Mode m) { p.send(json("t", "cam", "on", on, "w", m.width, "h", m.height, "fps", m.rate()).toString()); }

    /** Peringatan yang menunggu jawaban pengguna sebelum resolusi diturunkan. */
    static final class Ask { final String text, yes, no; final Mode to; long until; Ask(String a, String b, String c, Mode m) { text = a; yes = b; no = c; to = m; } }
    volatile Ask ask;
    private boolean agreed; private long askAfter; private int tightFor;                // berlaku sampai aplikasi ditutup
    private String quality() { return pref("quality", "sharp"); }
    /** Hanya pilihan Auto yang boleh menurunkan kualitas sendiri. */
    private boolean self() { return quality().equals("auto"); }
    private void raise(String why) {
        long now = SystemClock.elapsedRealtime();
        if (ask != null || floating || now < askAfter || mode == null) return;
        List<Mode> all = Mode.candidates(modes, AUTO, AUTO);
        Mode to = mode.height > 1088 ? Mode.atMost(all, 1088, 30).get(0) : Mode.below(all, mode);
        if (to == null || to.load() >= mode.load()) return;
        String name = to.height == 1080 ? "Full HD" : to.height + "p", was = mode.height > 1088 ? "2K" : mode.height == 1080 ? "Full HD" : mode.height + "p";
        Ask a = new Ask(why + ". Turunkan gambar ke " + name + "?", "Turunkan ke " + name, "Tetap " + was, to);
        a.until = now + 30_000;                                       // tidak dijawab = tetap
        ask = a;
        Log.i(TAG, "tanya: " + a.text);
        refresh();
    }
    void answer(boolean yes) {
        run(() -> {
            Ask a = ask;
            if (a == null) return;
            ask = null; askAfter = SystemClock.elapsedRealtime() + 600_000;       // jangan ditanya terus
            Log.i(TAG, "jawaban: " + (yes ? "turunkan" : "tetap"));
            if (yes) {
                if (a.to.height >= 1080) agreed = true;
                else { agreed = true; capLoad = a.to.load() * 1.02; capUntil = Long.MAX_VALUE; }
                askAfter = SystemClock.elapsedRealtime() + 60_000;
                Mode m = first();
                if (mode != null && !m.key().equals(mode.key())) change(m);
                toast("Gambar diturunkan sampai aplikasi ditutup. Bisa dikembalikan di Pengaturan.");
            }
            if (link != null) link.broadcast(state());
            refresh();
        });
    }

    private List<Mode> candidates() {
        if (agreed) return Mode.atMost(Mode.candidates(modes, AUTO, AUTO), 1088, 30);
        List<Mode> l = Mode.candidates(modes, pref("res", AUTO), pref("fps", AUTO));
        if (!pref("res", AUTO).equals(AUTO)) return l;                // pilihan manual tidak diutak-atik
        // Detail yang tidak akan terlihat atau tersimpan hanya membuat TV panas dan rekaman tersendat.
        String power = quality();
        if (mp4 && !power.equals("sharp")) { int[] s = Recorder.Mp4.encodedSize(l.get(0)); return Mode.atMost(l, s == null ? 1080 : s[1], 30); }
        if ((floating && !recording) || power.equals("light")) return Mode.atMost(l, 720, 30);
        if (power.equals("sharp") || power.equals("auto")) return l;
        // Adem: hanya yang bisa dibuka decoder hardware. HP selalu lewat hardware.
        List<Mode> hw = new ArrayList<>();
        for (Mode m : l) if (remote != null || hardware(m)) hw.add(m);
        return hw.isEmpty() ? Mode.atMost(l, 720, 30) : Mode.atMost(hw, 1088, 30);
    }
    private boolean mp4;                                              // rekaman MP4 sedang disiapkan atau berjalan
    /** Pindah ke mode yang paling cocok untuk keadaan sekarang, bila berbeda. */
    private void adapt() {
        if (!live || mode == null || modes.isEmpty() || recorder instanceof Recorder.Avi) return;
        Mode m = first();
        if (!m.key().equals(mode.key())) change(m);
    }
    /** Mulai dari yang tertinggi, kecuali baru saja terbukti tidak sanggup dalam sehari terakhir. */
    private Mode first() {
        List<Mode> l = candidates();
        boolean recent = System.currentTimeMillis() - prefs.getLong("crashAt", 0) < 3600_000L;
        if (recent) for (Mode m : l) if (m.key().equals(pref("crash", ""))) {
            Mode b = Mode.below(l, m);
            if (b != null) toast("Aplikasi berhenti mendadak saat memakai " + m.width + " × " + m.height + ", jadi sementara dibuka di " + b.width + " × " + b.height + ". Pilih Kualitas di Pengaturan untuk mengembalikan.");
            return b != null ? b : m;
        }
        if (SystemClock.elapsedRealtime() < capUntil) for (Mode m : l) if (m.load() < capLoad * 0.99) return m;
        return l.get(0);
    }
    /** Menjalankan mode; kalau webcam menolak, turun satu tingkat. */
    private void begin(Mode m) throws IOException {
        while (true) {
            prefs.edit().putString("trying", m.key()).commit();       // kalau aplikasi mati mendadak, mode ini dihindari berikutnya
            boolean hw = hardware(m);
            try { cam.start(m, hw); jpeg = hw ? new HwJpeg(cam) : null; break; }
            catch (IOException e) {
                Log.w(TAG, text(e));
                Mode b = Mode.below(candidates(), m);
                if (b == null) throw e;
                cap(m); m = b;                                        // dicoba naik lagi nanti
            }
        }
        mode = m;
        Log.i(TAG, "mode " + m + (jpeg != null ? " hardware" : " CPU"));
        cam.light(level());
        if (jpeg != null) renderer.setInput(null, jpeg); else renderer.setInput(cam, null);
        pilot.reset(); lastShown = lastRx = lastBad = 0; live = true;
        if (upSince == 0) upSince = SystemClock.elapsedRealtime();
        say("");
    }
    private void change(Mode m) {
        if (m == null) return;
        boolean avi = recorder instanceof Recorder.Avi;
        if (avi) stopRecording(true);
        if (remote != null) { mode = m; order(remote.peer, true, m); pilot.reset(); }
        else if (cam != null) {
            stopJpeg();
            renderer.setInput(null, null);
            cam.stop();
            try { begin(m); } catch (IOException e) { closeSource(); say(text(e) + "\nTekan OK untuk mencoba lagi."); }
        }
        if (avi) { if (live) startRecording(true); else endMic(); }
        refresh();
    }
    private void closeSource() {
        live = false; ask = null;
        if (recorder instanceof Recorder.Avi) { stopRecording(true); endMic(); }
        if (remote != null) { Remote r = remote; remote = null; if (mode != null) order(r.peer, false, mode); r.stop(); }
        stopJpeg();
        if (renderer != null) renderer.setInput(null, null);
        if (cam != null) { cam.close(); cam = null; }
        prefs.edit().remove("trying").apply();
        mode = null; openKey = "";
        lowLatencyWifi(false);
        refresh();
    }
    private void stopJpeg() { if (jpeg != null) { jpeg.stop(); jpeg = null; } }
    private boolean hardware(Mode m) { return !prefs.getBoolean("hwBad", false) && HwJpeg.fits(m); }
    private void dropped() { drops.add(SystemClock.elapsedRealtime()); }
    private void lost() {
        if (renderer != null && renderer.dead) {                      // GPU kehabisan memori atau driver bermasalah
            closeSource(); renderer = null;
            if (retries++ < 2) start(); else say("Tampilan berhenti. Tekan OK untuk mencoba lagi.");
            return;
        }
        if (cam == null) return;
        boolean never = renderer != null && renderer.shown == 0;
        Mode failed = mode;
        cuts.add(SystemClock.elapsedRealtime());
        Log.i(TAG, "aliran putus di " + failed + ", tampil " + (renderer == null ? 0 : renderer.shown) + " gambar, webcam " + (findUsb(openKey) == null ? "lepas dari USB" : "masih tercolok"));
        closeSource();
        // Putus di awal belum tentu salah resolusinya: baru turun setelah dua kali, dan hanya sementara.
        if (never && failed != null && ++starts >= 2) { starts = 0; if (self()) cap(failed); else slow = true; }
        long now = SystemClock.elapsedRealtime();
        if (now - lastTry > 60000) retries = 0;
        lastTry = now;
        // Terus dicoba selama aplikasi terbuka: cepat di awal, lalu tiap 5 detik.
        retries++;
        say(retries < 5 ? "Gambar terputus, menyambung lagi…" : "Webcam terus terputus, masih dicoba. Periksa kabel atau pindahkan ke port USB lain.");
        work.schedule(guard(this::openSource), retries == 1 ? 300 : retries < 5 ? 1200 : 5000, TimeUnit.MILLISECONDS);
    }
    /** Setelah turun, tunggu 3 menit sebelum mencoba naik; makin lama bila berulang. */
    private void cap(Mode m) {
        long now = SystemClock.elapsedRealtime();
        capWait = capUntil > 0 && now - capUntil < 600_000 ? Math.min(CAP_MAX, capWait * 3) : CAP_MIN;
        capLoad = m.load(); capUntil = now + capWait;
    }
    private static int rate(int n, double seconds) { return (int) Math.round(Math.max(0, n) / seconds); }
    private int heat() { return app.getSystemService(PowerManager.class).getCurrentThermalStatus(); }
    private boolean slow;                                                           // mode ini berulang kali gagal dibuka
    private long upSince;
    private int starts, stalls; private String lastDevice = "";
    private final ArrayDeque<Long> cuts = new ArrayDeque<>();                      // aliran putus padahal webcam tetap tercolok
    private long autoStopped;
    private void lowLatencyWifi(boolean on) {
        if (on && wifi == null) { wifi = app.getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "kamera"); wifi.setReferenceCounted(false); wifi.acquire(); }
        else if (!on && wifi != null) { wifi.release(); wifi = null; }
    }

    // ------------------------------------------------------------ setiap detik
    private void tick() {
        if (!active) return;
        long at = SystemClock.elapsedRealtime();
        double dt = Math.max(0.2, (at - lastTick) / 1000.0); lastTick = at;
        long cpu = android.os.Process.getElapsedCpuTime();
        load = (int) Math.min(100, Math.round((cpu - lastCpu) / dt / 10 / Runtime.getRuntime().availableProcessors())); lastCpu = cpu;
        heat.poll();
        while (!drops.isEmpty() && SystemClock.elapsedRealtime() - drops.peek() > 120000) drops.poll();
        while (!cuts.isEmpty() && SystemClock.elapsedRealtime() - cuts.peek() > 120000) cuts.poll();
        ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
        app.getSystemService(ActivityManager.class).getMemoryInfo(mem);
        boolean tight = mem.lowMemory || mem.availMem < mem.threshold * 5 / 4;
        int shownNow = 0, received = 0, broken = 0;
        if (live && renderer != null && mode != null) {
            int n = renderer.shown;
            shownNow = rate(n - lastShown, dt); lastShown = n;
            if (cam != null) {
                int[] s = cam.stats();
                received = rate(s[0] - lastRx, dt); broken = rate(s[1] - lastBad, dt); lastRx = s[0]; lastBad = s[1];
            } else if (remote != null) {
                Link.Peer p = remote.peer;
                received = p.captured; broken = p.skipped;
                if (remote.problem != null) { String why = remote.problem; closeSource(); say(why); return; }
            }
            if (jpeg != null && jpeg.problem != null) {
                prefs.edit().putBoolean("hwBad", true).apply();
                toast("Decoder hardware gagal, kamera pindah ke CPU dengan kualitas lebih ringan.");
                change(first());
                return;
            }
            if (!self()) watch(tight);
            String pressure = !self() ? null : tight ? "RAM TV hampir penuh" : heat() >= PowerManager.THERMAL_STATUS_MODERATE || heat.cpu >= Heat.HOT ? "TV terlalu panas" : null;
            if (pilot.step(mode.fps, received, shownNow, broken, pressure) == AutoPilot.Move.DOWN) {
                if (cam != null && pressure == null && received == 0 && stalls++ < 2) {
                    Log.i(TAG, "webcam diam, dibuka ulang di mode yang sama"); change(mode); return;
                }
                stalls = 0;
                if (!self()) {
                    trouble = pilot.why; pilot.reset();
                    raise(received == 0 ? "Webcam tidak mengirim gambar" : "Gambar tersendat, hanya " + shownNow + " FPS, karena " + trouble);
                    return;
                }
                Log.i(TAG, "turun dari " + mode + ": " + pilot.why + ", diterima " + received + ", tampil " + shownNow + ", rusak " + broken + ", RAM " + (mem.availMem >> 20) + " MB, suhu " + heat.cpu);
                Mode b = Mode.below(candidates(), mode);
                if (b != null) { cap(mode); trouble = pilot.why; toast("Kualitas diturunkan ke " + b + " karena " + pilot.why + "."); change(b); }
                else { trouble = pilot.why; pilot.reset(); }
            } else if (pilot.settled()) {
                starts = stalls = 0; trouble = ""; prefs.edit().remove("trying").apply();
                // Keadaan sudah tenang: coba lagi kualitas yang lebih tinggi.
                if (capLoad > 0 && at > capUntil && !recording) { Log.i(TAG, "mencoba kualitas lebih tinggi"); capLoad = 0; adapt(); }
            }
        }
        watchRecording();
        diag = diagnose(shownNow, received, broken, mem, tight);
        if (link != null && !Link.addresses().equals(linkIps)) { stopLink(); startLink(); }
        if (link != null && !link.peers().isEmpty()) link.broadcast(state());
        refresh();
    }

    /** Memantau RAM, panas, dan daya; hanya memperingatkan, keputusan ada di pengguna. */
    private void watch(boolean tight) {
        if (ask != null && SystemClock.elapsedRealtime() > ask.until) { ask = null; askAfter = SystemClock.elapsedRealtime() + 600_000; Log.i(TAG, "tidak dijawab, resolusi tetap"); }
        tightFor = tight ? tightFor + 1 : 0;
        if (tightFor >= 4) raise("RAM TV hampir penuh, aplikasi bisa ditutup sistem");
        else if (heat.cpu >= Heat.ASK) raise("CPU TV sudah " + Math.round(heat.cpu) + " °C");
        else if (heat() >= PowerManager.THERMAL_STATUS_MODERATE) raise("TV terlalu panas");
        else if (drops.size() >= 2) raise("Webcam lepas dari USB " + drops.size() + " kali, kemungkinan daya kurang");
        else if (slow) { slow = false; raise("Gambar beberapa kali gagal dibuka"); }
    }
    static String clock(long sec) { return String.format(Locale.US, "%02d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60); }

    private List<Diag> diagnose(int shownNow, int received, int broken, ActivityManager.MemoryInfo mem, boolean tight) {
        List<Diag> l = new ArrayList<>();
        Mode m = mode;
        boolean any = !webcams().isEmpty();
        l.add(cam != null ? new Diag("Kamera", received > 0 ? "ok" : "warn", usbName(cam.device) + (received > 0 ? " aktif" : " belum mengirim gambar"))
                : remote != null ? new Diag("Kamera", shownNow > 0 ? "ok" : "warn", remote.peer.name + (shownNow > 0 ? " aktif" : " belum mengirim gambar"))
                : new Diag("Kamera", any ? "warn" : "bad", any ? "Terdeteksi, belum terbuka" : "Tidak ada kamera"));
        l.add(upSince == 0 ? new Diag("Uptime", "off", "Kamera belum menyala", true)
                : new Diag("Uptime", "ok", "Kamera menyala " + clock((SystemClock.elapsedRealtime() - upSince) / 1000) + " sejak aplikasi dibuka", true));
        if (m == null) l.add(new Diag("Gambar", "off", "Belum ada gambar"));
        else {
            String size = remote != null && remote.width > 0 ? remote.width + " × " + remote.height : m.width + " × " + m.height;
            boolean slow = shownNow < m.fps * 0.8;
            l.add(new Diag("Gambar", slow ? "warn" : "ok", size + ", " + shownNow + " dari " + m.rate() + " FPS" + (cam == null ? "" : jpeg != null ? ", hardware" : ", CPU")
                    + (!slow ? "" : received > 0 && received < m.fps * 0.8 ? ". Kamera melambat, biasanya karena cahaya kurang" : trouble.isEmpty() ? "" : ". " + trouble)));
        }
        if (remote != null) {
            l.add(new Diag("Jaringan", broken > 2 ? "warn" : "ok", broken > 2 ? "WiFi tertinggal, " + broken + " gambar dilewati. Dekatkan ke router" : "Lancar"));
        } else {
            int cut = drops.size(), ma = cam == null || cam.device.getConfigurationCount() == 0 ? 0 : cam.device.getConfiguration(0).getMaxPower();
            String asks = ma > 0 ? "Webcam meminta " + ma + " mA" : "";
            l.add(cut >= 2 ? new Diag("Daya", "bad", "Terputus " + cut + " kali dalam 2 menit, kemungkinan daya kurang. Coba port lain atau hub USB berdaya")
                    : cam == null ? new Diag("Daya", "off", "Menunggu webcam")
                    : new Diag("Daya", ma > 500 ? "warn" : "ok", ma > 500 ? asks + ", di atas batas umum USB 2.0 (500 mA)" : "Stabil. " + asks));
            int speed = cam == null ? -1 : cam.speed();
            boolean damaged = broken > Math.max(2, received / 10);
            l.add(cam == null ? new Diag("Kabel", "off", "Menunggu webcam")
                    : speed == 1 || speed == 2 ? new Diag("Kabel", "bad", "Hanya kecepatan USB 1.1. Kabel atau port tidak cocok untuk video")
                    : cuts.size() >= 2 ? new Diag("Kabel", "warn", "Gambar putus " + cuts.size() + " kali dalam 2 menit, webcam tetap tercolok")
                    : damaged ? new Diag("Kabel", "warn", broken + " gambar rusak per detik. Coba kabel lebih pendek atau port lain")
                    : new Diag("Kabel", "ok", speed == 3 ? "USB 2.0, 480 Mbps" : speed >= 5 ? "USB 3" : "Data utuh"));
        }
        boolean mute = muted();
        String p = sound == null ? null : sound.problem;
        l.add(new Diag("Mic", p != null ? "bad" : mute ? "off" : "ok", p != null ? p : mute ? "Mati, menyala saat merekam" : sound != null ? "Sedang merekam" : "Siap, hanya dibuka saat merekam"));
        float c = heat.cpu;
        l.add(Float.isNaN(c) ? new Diag("Suhu", "off", heat.allowed() ? "Tidak terbaca" : "Perlu izin khusus lewat Mac")
                : new Diag("Suhu", c >= Heat.HOT ? "bad" : c >= Heat.WARM ? "warn" : "ok", "CPU " + Math.round(c) + " °C" + (c >= Heat.HOT ? ", terlalu panas" : c >= Heat.WARM ? ", mulai panas" : "")));
        l.add(new Diag("Beban", load >= 60 ? "warn" : "ok", "Aplikasi memakai " + load + "% CPU"));
        int hot = heat();
        if (hot > 0) l.add(new Diag("Status panas", hot >= PowerManager.THERMAL_STATUS_MODERATE ? "bad" : "warn", hot >= PowerManager.THERMAL_STATUS_MODERATE ? "TV terlalu panas" : "TV mulai panas"));
        l.add(new Diag("RAM", tight ? "bad" : mem.availMem < mem.threshold * 2 ? "warn" : "ok", (mem.availMem >> 20) + " MB tersisa"));
        try { l.addAll(health.read(app, place())); } catch (RuntimeException e) { Log.w(TAG, "diagnostik", e); }
        return l;
    }

    // ------------------------------------------------------------ foto dan video
    private String fileName(String ext) { return "KUKA_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + "." + ext; }
    private String place() {
        List<Store.Place> all = Store.places(app, prefs.getString("tree", null));
        for (Store.Place p : all) if (p.id.equals(pref("place", ""))) return p.id;
        return all.get(0).id;
    }

    void photo() {
        run(() -> {
            if (!live) { start(); return; }
            Store.Out o = null;
            try {
                byte[] raw = cam != null && renderer.look.plain() ? cam.snapshot() : null;   // asli dari webcam bila tanpa efek
                Bitmap b = raw != null ? null : renderer.capture();
                if (raw == null && b == null) throw new IOException("belum ada gambar");
                o = Store.create(app, place(), fileName("jpg"));
                OutputStream s = new FileOutputStream(o.fd.getFileDescriptor());
                if (raw != null) s.write(raw); else { if (!b.compress(Bitmap.CompressFormat.JPEG, 95, s)) throw new IOException("tidak bisa disimpan"); b.recycle(); }
                o.commit();
                toast("Foto tersimpan: " + o.name);
            } catch (Exception e) { if (o != null) o.abort(); toast("Foto gagal: " + text(e)); }
        });
    }
    void record() { run(() -> { if (recorder != null) stopRecording(); else if (SystemClock.elapsedRealtime() - autoStopped < 5000 && autoStopped > 0) { autoStopped = 0; toast("Rekaman sudah berhenti sendiri dan tersimpan. Tekan lagi untuk merekam baru."); } else if (live) startRecording(); else start(); }); }

    private void startRecording() { startRecording(false); }
    /** next: lanjutan rekaman yang sama, jadi mic yang sudah dimatikan pengguna tetap mati. */
    private void startRecording(boolean next) {
        if (recorder != null || mode == null) return;
        if (!next && !micOn) micOn = autoMic = true;                  // perintah merekam menyalakan mic, mati lagi setelah selesai
        Store.Out o = null;
        try {
            long t0 = SystemClock.elapsedRealtime();
            boolean avi = pref("format", "mp4").equals("avi") && cam != null && mode.type == 0;
            if (!avi) { mp4 = true; adapt(); } else if (floating) { recording = true; adapt(); }
            if (mode == null) throw new IOException("kamera terputus");
            avi = avi && mode.type == 0;
            long t1 = SystemClock.elapsedRealtime();
            o = Store.create(app, place(), fileName(avi ? "avi" : "mp4"));
            if (o.freeBytes() < Recorder.RESERVE * 2) throw new IOException("ruang penyimpanan hampir habis");
            AudioDeviceInfo dev = null; String peer = null;
            String want = pref("mic", AUTO);
            if (want.startsWith("hp:")) { peer = want.substring(3); if (link == null || link.peer(peer) == null || !link.peer(peer).mic) throw new IOException("mic HP belum tersambung"); }
            else if (!want.equals("none")) dev = mic(want);
            AudioDeviceInfo d = dev;
            Recorder.SoundMaker maker = dev == null && peer == null ? null : sink -> sound = new Sound(d, muted(), sink);
            boolean side = renderer.look.sideways();
            Mode shape = remote != null && remote.width > 0 ? new Mode(0, 0, remote.width, remote.height, mode.fps) : mode;
            if (side) shape = new Mode(0, 0, shape.height, shape.width, shape.fps);
            recorder = avi ? new Recorder.Avi(o, cam, maker) : new Recorder.Mp4(o, renderer, shape, maker);
            Log.i(TAG, "rekam siap: kamera " + (t1 - t0) + " ms, file dan encoder " + (SystemClock.elapsedRealtime() - t1) + " ms");
            pilot.reset();
            soundPeer = peer; recording = true;
            tellMic();
            if (maker == null) toast("Merekam tanpa suara.");
            Recorder r = recorder; Sound s = sound;
            if (d != null) work.schedule(guard(() -> {
                AudioDeviceInfo got = recorder == r && s != null ? s.routed() : null;
                if (recorder == r && s != null && s.problem != null) toast(s.problem + ". Video tetap direkam tanpa suara.");
                if (got != null && got.getId() != d.getId()) toast("Perhatian: TV memakai mic lain, yaitu " + Sound.label(got));
            }), 1, TimeUnit.SECONDS);
        } catch (Exception e) {
            sound = null; recorder = null; recording = false; mp4 = false;
            endMic();
            if (o != null) o.abort();
            toast("Rekaman gagal: " + text(e));
            adapt();
        }
        refresh();
    }
    private void stopRecording() { stopRecording(false); }
    /** keep: mode kamera jangan diganti, karena rekaman langsung dilanjutkan atau kamera sedang ditutup. */
    private void stopRecording(boolean keep) {
        Recorder r = recorder;
        if (r == null) return;
        Exception why = r.failure();
        recorder = null; sound = null; soundPeer = null; recording = false; mp4 = false; recordLine = "";
        tellMic();
        try {
            if (r.stop() == 0) { r.out.abort(); toast("Rekaman kosong, tidak disimpan."); }
            else { r.out.commit(); toast(why == null ? "Video tersimpan: " + r.out.name : "Rekaman berhenti (" + text(why) + "). Bagian yang ada tersimpan: " + r.out.name); }
        } catch (Exception e) {
            try { r.out.commit(); } catch (Exception ignored) { }     // jangan dibuang, mungkin masih bisa diselamatkan
            toast("Rekaman mungkin tidak utuh: " + text(e));
        }
        pilot.reset();
        if (!keep) endMic();
        if (!keep) adapt();                                           // kembali ke kualitas tertinggi
        refresh();
    }
    private void watchRecording() {
        Recorder r = recorder;
        if (r == null) return;
        long sec = (System.nanoTime() - r.startedAt) / 1_000_000_000L;
        recordLine = String.format(Locale.US, "%02d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60);
        boolean full = r.out.freeBytes() < Recorder.RESERVE;
        if (r.failure() != null || full) { autoStopped = SystemClock.elapsedRealtime(); Log.w(TAG, "rekaman berhenti sendiri", r.failure()); stopRecording(); if (full) toast("Penyimpanan hampir penuh, rekaman dihentikan."); }
        else if (r.size() > (r instanceof Recorder.Avi ? MAX_AVI : MAX_MP4)) { stopRecording(true); startRecording(true); }
    }
    String recordDetail() { Recorder r = recorder; return r == null ? "" : (r.size() >> 20) + " MB, " + r.detail(); }

    // ------------------------------------------------------------ mic
    /** Selalu mati saat aplikasi dibuka; tidak disimpan. */
    private volatile boolean micOn, autoMic;
    boolean muted() { return !micOn; }
    private void endMic() { if (autoMic) { micOn = autoMic = false; tellMic(); } }
    void mute() {
        run(() -> {
            boolean m = !muted();
            micOn = !m; autoMic = false;
            if (sound != null) sound.setMuted(m);
            tellMic();
            toast(m ? "Mic mati." : recorder != null ? "Mic nyala." : "Mic nyala, siap dipakai saat merekam.");
            refresh();
        });
    }
    private void tellMic() { if (link != null) for (Link.Peer p : link.peers()) p.send(json("t", "mic", "on", p.id.equals(soundPeer) && !muted()).toString()); }
    private List<AudioDeviceInfo> mics() {
        List<AudioDeviceInfo> out = new ArrayList<>();
        if (!granted(Manifest.permission.RECORD_AUDIO)) return out;
        for (AudioDeviceInfo d : app.getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            int t = d.getType();
            if (d.isSource() && t != AudioDeviceInfo.TYPE_TELEPHONY && t != AudioDeviceInfo.TYPE_REMOTE_SUBMIX
                    && t != AudioDeviceInfo.TYPE_FM_TUNER && t != AudioDeviceInfo.TYPE_TV_TUNER) out.add(d);
        }
        out.sort((a, b) -> Boolean.compare(isUsb(b), isUsb(a)));      // mic webcam diutamakan
        return out;
    }
    private static boolean isUsb(AudioDeviceInfo d) { return d.getType() == AudioDeviceInfo.TYPE_USB_DEVICE || d.getType() == AudioDeviceInfo.TYPE_USB_HEADSET; }
    private static String micKey(AudioDeviceInfo d) { return "tv:" + d.getType() + ":" + d.getProductName(); }
    private AudioDeviceInfo mic(String want) {
        List<AudioDeviceInfo> l = mics();
        for (AudioDeviceInfo d : l) if (micKey(d).equals(want)) return d;
        return l.isEmpty() ? null : l.get(0);
    }

    // ------------------------------------------------------------ setelan (dipakai layar TV dan halaman HP)
    private int level() { switch (pref("light", "0")) { case "1": return 1; case "2": return 2; default: return 0; } }
    private Look look() {
        Look l = new Look();
        l.rotate = Integer.parseInt(pref("rotate", "0"));
        l.flipH = pref("flipH", "0").equals("1"); l.flipV = pref("flipV", "0").equals("1");
        int v = level();
        l.gain = v == 0 ? 1 : v == 1 ? 1.15f : 1.35f; l.gamma = v == 0 ? 1 : v == 1 ? 1.3f : 1.7f;
        l.bright = Integer.parseInt(pref("bright", "0")) * 0.06f;
        l.contrast = 1 + Integer.parseInt(pref("contrast", "0")) * 0.12f;
        return l;
    }

    List<Setting> settings() {
        List<Setting> l = new ArrayList<>();
        boolean avi = recording && recorder instanceof Recorder.Avi;
        Setting s = new Setting("source", "Kamera", pref("source", AUTO)).add(AUTO, "Otomatis (webcam)");
        List<UsbDevice> usbs = webcams();
        for (UsbDevice d : usbs) s.add(usbKey(d), usbName(d) + (usbs.size() > 1 ? " " + (usbs.indexOf(d) + 1) : ""));
        Link k = link;
        if (k != null) for (Link.Peer p : k.peers()) if (p.cam) s.add("hp:" + p.id, p.name + " (WiFi)");
        if (!s.has(s.value)) s.add(s.value, pref("name:" + s.value, "Webcam") + " (tidak tersambung)");
        s.locked = avi; l.add(s);

        List<Mode> all = new ArrayList<>(modes);
        all.sort((a, b) -> Integer.compare(b.width * b.height, a.width * a.height));
        l.add(new Setting("quality", "Kualitas", quality()).add("sharp", "2K, tanya sebelum turun").add("auto", "Auto, menyesuaikan").add("cool", "Full HD, lebih adem").add("light", "Ringan"));
        s = new Setting("res", "Resolusi", pref("res", AUTO)).add(AUTO, "Auto (ikut Kualitas)");
        for (Mode m : all) if (!s.has(m.size())) s.add(m.size(), m.width + " × " + m.height);
        if (!s.has(s.value)) s.add(s.value, s.value.replace("x", " × "));
        s.locked = avi; l.add(s);
        s = new Setting("fps", "FPS", pref("fps", AUTO)).add(AUTO, "Auto");
        TreeSet<Integer> rates = new TreeSet<>(Comparator.reverseOrder());
        for (Mode m : all) if (pref("res", AUTO).equals(AUTO) || m.size().equals(pref("res", AUTO))) rates.add(m.rate());
        for (int r : rates) s.add("" + r, r + " FPS");
        if (!s.has(s.value)) s.add(s.value, s.value + " FPS (tidak didukung di resolusi ini)");
        s.locked = avi; l.add(s);

        l.add(new Setting("light", "Cahaya kurang", pref("light", "0")).add("0", "Normal").add("1", "Redup").add("2", "Gelap (FPS bisa turun)"));
        s = new Setting("bright", "Kecerahan", pref("bright", "0")); for (int i = -3; i <= 3; i++) s.add("" + i, i > 0 ? "+" + i : "" + i); l.add(s);
        s = new Setting("contrast", "Kontras", pref("contrast", "0")); for (int i = -3; i <= 3; i++) s.add("" + i, i > 0 ? "+" + i : "" + i); l.add(s);
        l.add(new Setting("flipH", "Cermin horizontal", pref("flipH", "0")).add("0", "Mati").add("1", "Nyala"));
        l.add(new Setting("flipV", "Balik vertikal", pref("flipV", "0")).add("0", "Mati").add("1", "Nyala"));
        l.add(new Setting("rotate", "Rotasi", pref("rotate", "0")).add("0", "0°").add("90", "90°").add("180", "180°").add("270", "270°"));

        s = new Setting("mic", "Sumber mic", pref("mic", AUTO)).add(AUTO, "Otomatis (webcam)");
        for (AudioDeviceInfo d : mics()) if (!s.has(micKey(d))) s.add(micKey(d), Sound.label(d));
        if (k != null) for (Link.Peer p : k.peers()) if (p.mic) s.add("hp:" + p.id, p.name + " (WiFi)");
        s.add("none", "Tanpa suara");
        if (!s.has(s.value)) s.add(s.value, "Mic tidak tersambung");
        s.locked = recording; l.add(s);
        s = new Setting("format", "Format video", pref("format", "mp4")).add("mp4", "MP4, hemat ruang").add("avi", "AVI, asli webcam tanpa efek");
        s.locked = recording; l.add(s);
        s = new Setting("place", "Simpan ke", place());
        for (Store.Place p : Store.places(app, prefs.getString("tree", null))) s.add(p.id, p.label);
        s.locked = recording; l.add(s);
        Setting ps = new Setting("pipSize", "Ukuran jendela kecil", pref("pipSize", "30")).add("22", "Kecil").add("30", "Sedang").add("42", "Besar");
        if (!ps.has(ps.value)) ps.add(ps.value, ps.value + "%");
        l.add(ps);
        Setting pp = new Setting("pipPos", "Posisi jendela kecil", pref("pipPos", "br")).add("br", "Kanan bawah").add("bl", "Kiri bawah").add("tr", "Kanan atas").add("tl", "Kiri atas");
        if (!pp.has(pp.value)) pp.add(pp.value, "Diatur sendiri");
        l.add(pp);
        l.add(new Setting("hud", "Sembunyikan tombol", pref("hud", "5")).add("3", "Setelah 3 detik").add("5", "Setelah 5 detik").add("10", "Setelah 10 detik"));
        return l;
    }

    /** Letak hasil mengatur dengan remote; dipakai lagi lain kali. */
    void savePip(int size, String pos) {
        prefs.edit().putString("pipSize", "" + size).putString("pipPos", pos).apply();
        run(() -> { if (link != null) link.broadcast(state()); refresh(); });
    }
    void set(String id, String value) {
        run(() -> {
            for (Setting s : settings()) if (s.id.equals(id)) {
                if (s.locked) { toast("Hentikan rekaman dulu untuk mengubah ini."); return; }
                if (!s.has(value) || s.value.equals(value)) return;
                prefs.edit().putString(id, value).apply();
                switch (id) {
                    case "source": closeSource(); retries = 0; asked = ""; openSource(); break;
                    case "quality": prefs.edit().remove("hwBad").apply();   // lanjut: coba lagi hardware
                    case "res": case "fps":
                        prefs.edit().remove("crash").apply(); ask = null; agreed = false; askAfter = 0; capLoad = 0; capUntil = 0;
                        if (mode != null) { Mode m = first(); if (m != mode) change(m); }
                        break;
                    case "light": if (cam != null) cam.light(level());   // lanjut ke bawah
                    case "bright": case "contrast": case "flipH": case "flipV": case "rotate": if (renderer != null) renderer.look = look(); break;
                    default:
                }
            }
            if (link != null) link.broadcast(state());
            refresh();
        });
    }

    // ------------------------------------------------------------ HP dan laptop
    void enableLink(boolean on) { run(() -> { prefs.edit().putBoolean("link", on).apply(); if (on) startLink(); else { stopLink(); if (remote != null) { closeSource(); openSource(); } } refresh(); }); }
    /** Mengganti kode, sehingga semua perangkat lama harus scan ulang. */
    void forget() { run(() -> { prefs.edit().remove("token").apply(); if (remote != null) closeSource(); stopLink(); startLink(); refresh(); }); }

    private void startLink() {
        if (link != null || !active) return;
        linkIps = Link.addresses();
        if (linkIps.isEmpty()) { linkUrl = ""; linkProblem = "TV belum tersambung ke WiFi."; return; }
        try {
            String token = prefs.getString("token", null);
            if (token == null) {
                // 12 huruf dari 30 pilihan (sekitar 59 bit): mudah diketik di Mac, mustahil ditebak karena tiap salah ditahan 1 detik.
                SecureRandom r = new SecureRandom(); StringBuilder b = new StringBuilder();
                for (int i = 0; i < 12; i++) b.append("abcdefghjkmnpqrstuvwxyz2345678".charAt(r.nextInt(30)));
                token = b.toString();
                prefs.edit().putString("token", token).apply();
            }
            File f = new File(app.getNoBackupFilesDir(), "tv.p12");
            KeyStore ks = KeyStore.getInstance("PKCS12");
            boolean ok = false;
            if (f.exists()) try (InputStream in = new FileInputStream(f)) { ks.load(in, SelfCert.PASS); ok = SelfCert.usable(ks, linkIps); } catch (Exception e) { Log.w(TAG, e); }
            if (!ok) { ks = SelfCert.create(linkIps); try (OutputStream out = new FileOutputStream(f)) { ks.store(out, SelfCert.PASS); } }
            Link l = new Link(n -> { try (InputStream in = app.getAssets().open("web/" + n)) { return in.readAllBytes(); } }, this, token);
            int port = l.start(ks, 8443);
            link = l; linkProblem = "";
            linkUrl = "https://" + linkIps.get(0) + ":" + port + "/#" + token;
        } catch (Exception e) { Log.w(TAG, e); linkUrl = ""; linkProblem = "Sambungan HP gagal dibuka: " + text(e); }
    }
    private void stopLink() { if (link != null) { link.stop(); link = null; } linkUrl = ""; }

    private String state() {
        JSONArray ss = new JSONArray(), ds = new JSONArray();
        for (Setting s : settings()) {
            JSONArray o = new JSONArray();
            for (String[] x : s.options) o.put(json("v", x[0], "label", x[1]));
            ss.put(json("id", s.id, "label", s.label, "value", s.value, "locked", s.locked, "options", o));
        }
        for (Diag d : diag) ds.put(json("label", d.label, "level", d.level, "text", d.text));
        Ask q = ask;
        return json("ask", q == null ? "" : q.text, "yes", q == null ? "" : q.yes, "no", q == null ? "" : q.no, "t", "state", "recording", recording, "time", recordLine, "muted", muted(), "settings", ss, "diag", ds).toString();
    }

    @Override public void joined(Link.Peer p) { run(() -> { p.send(state()); tellMic(); refresh(); }); }
    @Override public void left(Link.Peer p) {
        run(() -> {
            if (p.cam) reconnecting.add("cam:" + p.id);
            if (p.mic) reconnecting.add("mic:" + p.id);
            if (remote != null && remote.peer == p) { closeSource(); openSource(); }
            refresh();
        });
    }
    @Override public void media(Link.Peer p, int kind, boolean key, double t, byte[] d, int at, int end) {
        if (kind == Link.VIDEO) { Remote r = remote; if (r != null && r.peer == p) r.feed(key, d, at, end); }
        else if (kind == Link.AUDIO) { Sound s = sound; if (s != null && p.id.equals(soundPeer)) s.push(d, at, end); }
    }
    @Override public void text(Link.Peer p, String raw) {
        try {
            JSONObject j = new JSONObject(raw);
            switch (j.getString("t")) {
                case "set": set(j.getString("id"), j.getString("v")); break;
                case "do": act(j.getString("id")); break;
                case "st": p.captured = j.getInt("fps"); p.skipped = j.getInt("skip"); break;
                case "cfg": {
                    int w = j.getInt("w"), h = j.getInt("h");
                    if (w < 16 || h < 16 || w > 4096 || h > 4096) return;
                    p.width = w; p.height = h;
                    Remote r = remote;
                    if (r != null && r.peer == p) r.config(w, h);     // langsung di sini supaya urut dengan gambarnya
                    break;
                }
                case "offer": {
                    boolean c = j.getBoolean("cam"), m = j.getBoolean("mic");
                    run(() -> offer(p, c, m));
                    break;
                }
                default:
            }
        } catch (JSONException e) { Log.w(TAG, "pesan HP", e); }
    }
    private void offer(Link.Peer p, boolean c, boolean m) {
        String key = "hp:" + p.id;
        boolean newCam = c && !p.cam, newMic = m && !p.mic;
        p.cam = c; p.mic = m;
        prefs.edit().putString("name:" + key, p.name).apply();
        // Menekan "Jadikan kamera" di HP langsung menampilkannya. Sambung ulang otomatis tidak merebut layar.
        if (newCam && !reconnecting.remove("cam:" + p.id) && !(recorder instanceof Recorder.Avi)) {
            prefs.edit().putString("source", key).apply(); closeSource(); toast("Kamera " + p.name + " dipakai.");
        }
        if (newMic && !reconnecting.remove("mic:" + p.id) && !recording) { prefs.edit().putString("mic", key).apply(); toast("Mic " + p.name + " dipakai."); }
        if (!c && remote != null && remote.peer == p) { closeSource(); if (pref("source", AUTO).equals(key)) prefs.edit().putString("source", AUTO).apply(); }
        if (!m && pref("mic", AUTO).equals(key) && !recording) prefs.edit().putString("mic", AUTO).apply();
        openSource(); tellMic(); p.send(state()); refresh();
    }
    void act(String id) {
        switch (id) {
            case "photo": photo(); break;
            case "record": record(); break;
            case "mute": mute(); break;
            case "pip": main.post(() -> { if (floating) app.startService(new Intent(app, FloatService.class)); else if (ui != null) ui.pip(); }); break;
            case "askYes": answer(true); break;
            case "askNo": answer(false); break;
            case "close":
                main.post(() -> { if (floating) app.stopService(new Intent(app, FloatService.class)); else if (ui != null) ui.close(); });
                break;
            default:
        }
    }
}
