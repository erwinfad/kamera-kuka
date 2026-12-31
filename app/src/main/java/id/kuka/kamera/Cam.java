package id.kuka.kamera;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Webcam UVC yang sedang terbuka. */
final class Cam {
    final UsbDevice device;
    final List<Mode> modes = new ArrayList<>();
    Mode mode;
    private final UsbDeviceConnection connection;
    private long h;

    static List<UsbDevice> list(UsbManager usb) {
        List<UsbDevice> out = new ArrayList<>();
        for (UsbDevice d : usb.getDeviceList().values())
            for (int i = 0; i < d.getInterfaceCount(); i++)
                if (d.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO
                        && d.getInterface(i).getInterfaceSubclass() == 2) { out.add(d); break; }
        out.sort((a, b) -> a.getDeviceName().compareTo(b.getDeviceName()));
        return out;
    }

    Cam(UsbManager usb, UsbDevice d) throws IOException {
        System.loadLibrary("kukacam");
        device = d;
        connection = usb.openDevice(d);
        if (connection == null) throw new IOException("Webcam tidak bisa dibuka");
        h = nOpen(connection.getFileDescriptor(), connection.getRawDescriptors());
        if (h == 0) { connection.close(); throw new IOException("Webcam ini tidak dikenali atau sedang dipakai"); }
        int[] v = nModes(h);
        for (int i = 0; i < v.length; i += 6)
            modes.add(new Mode(i / 6, v[i], v[i + 3], v[i + 4], 1e7 / (v[i + 5] & 0xffffffffL)));
    }

    void start(Mode m, boolean hardware) throws IOException {
        int err = nStart(h, m.index, hardware);
        if (err != 0) throw new IOException("Webcam menolak mode " + m + " (kode " + err + ")");
        mode = m;
    }
    void stop() { nStop(h); mode = null; }
    void close() { if (h != 0) { nClose(h); h = 0; connection.close(); } }

    boolean lost() { return nLost(h); }
    int waitFrame(int ms, long[] meta) { return nWaitFrame(h, ms, meta); }
    ByteBuffer plane(int slot, int plane) { return nPlane(h, slot, plane); }
    void releaseFrame(int slot) { nReleaseFrame(h, slot); }
    byte[] snapshot() { return nSnapshot(h, 3000); }
    void tap(boolean on) { nTap(h, on); }
    int nextJpeg(ByteBuffer dst, long[] pts, int ms) { return nNextJpeg(h, ms, dst, pts); }
    int tapRead(ByteBuffer dst, long[] pts) { return nTapRead(h, 200, dst, pts); }
    int speed() { return nSpeed(h); }
    void light(int level) { nLight(h, level); }
    /** diterima, rusak, dilewati */
    int[] stats() { return nStats(h); }

    private static native long nOpen(int fd, byte[] descriptors);
    private static native void nClose(long h);
    private static native int[] nModes(long h);
    private static native int nStart(long h, int index, boolean hardware);
    private static native void nStop(long h);
    private static native boolean nLost(long h);
    private static native int nWaitFrame(long h, int ms, long[] meta);
    private static native ByteBuffer nPlane(long h, int slot, int plane);
    private static native void nReleaseFrame(long h, int slot);
    private static native byte[] nSnapshot(long h, int ms);
    private static native void nTap(long h, boolean on);
    private static native int nNextJpeg(long h, int ms, ByteBuffer dst, long[] pts);
    private static native int nTapRead(long h, int ms, ByteBuffer dst, long[] pts);
    private static native int nSpeed(long h);
    private static native boolean nLight(long h, int level);
    private static native int[] nStats(long h);
}
