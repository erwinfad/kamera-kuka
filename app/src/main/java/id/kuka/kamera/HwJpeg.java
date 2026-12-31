package id.kuka.kamera;

import android.media.*;
import android.os.Process;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;

/** Membuka MJPEG webcam dengan decoder hardware TV, sehingga CPU hanya memindahkan data. */
final class HwJpeg implements Video {
    private static final String[] TYPES = {"video/x-motion-jpeg", "video/mjpeg"};
    private final Cam cam; private final Mode mode;
    private volatile boolean running = true;
    private Thread thread;
    /** Terisi bila hardware gagal; mesin lalu pindah ke CPU. */
    volatile String problem;

    HwJpeg(Cam cam) { this.cam = cam; mode = cam.mode; }

    private static MediaCodecInfo find(Mode m, String[] type) {
        if (m.type != 0) return null;
        for (MediaCodecInfo i : Recorder.Mp4.codecs()) {
            if (i.isEncoder() || !i.isHardwareAccelerated()) continue;
            for (String t : i.getSupportedTypes()) for (String w : TYPES) if (t.equalsIgnoreCase(w)) {
                MediaCodecInfo.VideoCapabilities v = i.getCapabilitiesForType(t).getVideoCapabilities();
                if (v != null && v.areSizeAndRateSupported(m.width, m.height, m.rate())) { type[0] = t; return i; }
            }
        }
        return null;
    }
    static boolean fits(Mode m) { return find(m, new String[1]) != null; }

    @Override public int width() { return mode.width; }
    @Override public int height() { return mode.height; }
    @Override public boolean lost() { return cam.lost(); }
    @Override public void start(Surface out) { thread = new Thread(() -> run(out), "mjpeg"); thread.start(); }
    @Override public void stop() { running = false; if (thread != null) try { thread.join(4000); } catch (InterruptedException ignored) { } }

    private void run(Surface out) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        MediaCodec c = null;
        try {
            String[] type = new String[1];
            MediaCodecInfo info = find(mode, type);
            MediaFormat f = MediaFormat.createVideoFormat(type[0], mode.width, mode.height);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, mode.width * mode.height * 2);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, mode.rate());
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL);         // JPEG memakai rentang penuh
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_PAL);
            if (info.getCapabilitiesForType(type[0]).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency))
                f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            c = MediaCodec.createByCodecName(info.getName());
            c.configure(f, out, null, 0);
            c.start();
            Log.i(Engine.TAG, "decoder hardware " + info.getName() + " " + mode);
            MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
            long[] pts = new long[1];
            int input = -1, fed = 0, shown = 0;
            long last = System.nanoTime();
            while (running && !cam.lost()) {
                if (input < 0) input = c.dequeueInputBuffer(shown == 0 ? 20000 : 5000);
                if (input >= 0) {
                    int n = cam.nextJpeg(c.getInputBuffer(input), pts, 10);
                    if (n < 0) throw new IllegalStateException("gambar terlalu besar");
                    if (n > 0) { c.queueInputBuffer(input, 0, n, pts[0] / 1000, MediaCodec.BUFFER_FLAG_KEY_FRAME); input = -1; fed++; }
                }
                int newest = -1;
                for (int i; (i = c.dequeueOutputBuffer(b, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER; ) {
                    if (i < 0) continue;
                    if (newest >= 0) c.releaseOutputBuffer(newest, false);
                    newest = i;
                }
                if (newest >= 0) { c.releaseOutputBuffer(newest, true); shown++; fed = 0; last = System.nanoTime(); }
                else if (fed > 15 && System.nanoTime() - last > 2_500_000_000L) throw new IllegalStateException("tidak mengeluarkan gambar");
                if (input < 0 && fed == 0 && newest < 0) Thread.sleep(1);
            }
        } catch (Exception e) {
            Log.w(Engine.TAG, "decoder hardware gagal", e);
            problem = String.valueOf(e.getMessage());
        } finally {
            if (c != null) try { c.release(); } catch (RuntimeException e) { Log.w(Engine.TAG, e); }
        }
    }
}
