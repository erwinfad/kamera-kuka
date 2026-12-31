package id.kuka.kamera;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.regex.*;

/**
 * Suhu CPU dari layanan suhu Android. TV ini tidak mengizinkan aplikasi membaca sensornya langsung,
 * jadi butuh izin DUMP yang diberikan sekali lewat adb. Tanpa izin itu suhunya tidak ditampilkan.
 */
final class Heat {
    static final float WARM = 85, ASK = 90, HOT = 95;
    private static final Pattern CPU = Pattern.compile("mValue=([0-9.]+), mType=0,");
    private final Context app;
    /** NaN bila tidak terbaca. */
    volatile float cpu = Float.NaN;
    private volatile boolean busy;
    private long next;

    Heat(Context c) { app = c; }
    boolean allowed() { return app.checkSelfPermission(android.Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED; }

    /** Dipanggil tiap detik; membaca paling sering tiap 4 detik di thread terpisah. */
    void poll() {
        long now = System.nanoTime();
        if (busy || now < next || !allowed()) return;
        busy = true; next = now + 4_000_000_000L;
        Thread t = new Thread(() -> { try { cpu = parse(read()); } catch (Exception | LinkageError e) { cpu = Float.NaN; Log.w(Engine.TAG, "suhu", e); } finally { busy = false; } }, "suhu");
        t.setDaemon(true); t.start();
    }

    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi"})
    private static String read() throws Exception {
        IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "thermalservice");
        if (b == null) throw new IOException("layanan suhu tidak ada");
        ParcelFileDescriptor[] p = ParcelFileDescriptor.createPipe();
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(p[0])) {
            try { b.dumpAsync(p[1].getFileDescriptor(), new String[0]); } finally { p[1].close(); }
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] d = new byte[8192];
            for (int n; (n = in.read(d)) > 0 && o.size() < 200_000; ) o.write(d, 0, n);
            return new String(o.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Hanya bagian "Current temperatures"; nilai "Cached" di TV ini tidak pernah berubah. */
    static float parse(String dump) {
        int at = dump.indexOf("Current temperatures");
        if (at < 0) return Float.NaN;
        int end = dump.indexOf("Current cooling", at);
        Matcher m = CPU.matcher(end > 0 ? dump.substring(at, end) : dump.substring(at));
        float max = Float.NaN;
        while (m.find()) { float v = Float.parseFloat(m.group(1)); if (v > 0 && v < 150 && !(v <= max)) max = v; }
        return max;
    }
}
