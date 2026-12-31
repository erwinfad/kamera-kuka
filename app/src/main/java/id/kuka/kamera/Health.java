package id.kuka.kamera;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import java.text.SimpleDateFormat;
import java.util.*;

/** Diagnostik tambahan yang tidak butuh izin khusus: sisa penyimpanan, sinyal WiFi TV, dan kenapa aplikasi pernah tertutup. */
final class Health {
    private static final long DAY = 24 * 3600_000L;
    private List<Engine.Diag> last = Collections.emptyList(); private long next; private String place = "";

    /** Cukup diperbarui tiap 10 detik, atau saat tempat simpan diganti. */
    List<Engine.Diag> read(Context c, String to) {
        long now = System.nanoTime();
        if (!last.isEmpty() && now < next && to.equals(place)) return last;
        next = now + 10_000_000_000L; place = to;
        List<Engine.Diag> l = new ArrayList<>();
        l.add(storage(Store.free(c, to)));
        l.add(wifi(c));
        l.add(exits(c.getSystemService(ActivityManager.class).getHistoricalProcessExitReasons(null, 0, 10), System.currentTimeMillis()));
        return last = l;
    }

    static Engine.Diag storage(long free) {
        if (free < 0) return new Engine.Diag("Simpanan", "off", "Sisa ruang tidak terbaca", true);
        String s = free >= 1_000_000_000 ? String.format(new Locale("id"), "%.1f GB", free / 1e9) : free / 1_000_000 + " MB";
        return new Engine.Diag("Simpanan", free < 300_000_000 ? "bad" : free < 1_000_000_000 ? "warn" : "ok", s + " tersisa" + (free < 1_000_000_000 ? ". Pakai flashdisk atau hapus rekaman lama" : ""), true);
    }

    /** Hanya kuat sinyal dan kecepatannya. Nama WiFi tidak dibaca. */
    @SuppressWarnings("deprecation")
    private static Engine.Diag wifi(Context c) {
        WifiInfo i = c.getSystemService(WifiManager.class).getConnectionInfo();
        return wifi(i == null ? -127 : i.getRssi(), i == null ? 0 : i.getLinkSpeed());
    }
    static Engine.Diag wifi(int dbm, int mbps) {
        if (dbm <= -127 || dbm >= 0) return new Engine.Diag("WiFi", "off", "TV tidak memakai WiFi", true);
        return new Engine.Diag("WiFi", dbm < -80 ? "bad" : dbm < -70 ? "warn" : "ok", (dbm < -80 ? "Sinyal sangat lemah" : dbm < -70 ? "Sinyal lemah" : "Sinyal baik") + ", " + dbm + " dBm" + (mbps > 0 ? ", " + mbps + " Mbps" : ""), true);
    }

    private static Engine.Diag exits(List<ApplicationExitInfo> all, long now) {
        for (ApplicationExitInfo x : all) {
            String why = why(x.getReason());
            if (why != null && now - x.getTimestamp() < DAY)
                return new Engine.Diag("Riwayat", "warn", why + " pukul " + new SimpleDateFormat("HH.mm", Locale.US).format(new Date(x.getTimestamp())), true);
        }
        return new Engine.Diag("Riwayat", "ok", "Tidak ada penutupan paksa dalam 24 jam", true);
    }
    static String why(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "Ditutup sistem karena RAM penuh";
            case ApplicationExitInfo.REASON_CRASH: case ApplicationExitInfo.REASON_CRASH_NATIVE: return "Aplikasi berhenti karena kesalahan";
            case ApplicationExitInfo.REASON_ANR: return "Aplikasi ditutup karena tidak merespons";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "Ditutup sistem karena terlalu berat";
            default: return null;
        }
    }
}
