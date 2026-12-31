package id.kuka.kamera;

import android.media.*;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.concurrent.*;

/** Mendekode video H.264 dari HP langsung ke tekstur, selalu menampilkan gambar terbaru. */
final class Remote implements Video {
    private static final class Pkt { boolean key; byte[] data; }
    final Link.Peer peer;
    private final ArrayBlockingQueue<Pkt> queue = new ArrayBlockingQueue<>(8);
    private volatile boolean running = true, reset;
    private boolean waitKey = true;                                   // hanya disentuh thread jaringan
    volatile int width, height;
    volatile String problem;
    private Thread thread;

    Remote(Link.Peer peer) { this.peer = peer; width = peer.width; height = peer.height; }

    @Override public int width() { return width; }
    @Override public int height() { return height; }
    @Override public boolean lost() { return false; }
    @Override public void start(Surface out) { thread = new Thread(() -> run(out), "h264"); thread.start(); }
    @Override public void stop() { running = false; if (thread != null) { thread.interrupt(); try { thread.join(3000); } catch (InterruptedException ignored) { } } }
    void config(int w, int h) { width = w; height = h; waitKey = true; queue.clear(); reset = true; }

    void feed(boolean key, byte[] d, int at, int end) {
        if (waitKey && !key) return;
        Pkt p = new Pkt(); p.key = key; p.data = java.util.Arrays.copyOfRange(d, at, end);
        if (key) { waitKey = false; if (queue.size() > 2) queue.clear(); }
        if (!queue.offer(p)) { queue.clear(); waitKey = true; peer.send("{\"t\":\"key\"}"); }  // tertinggal: lompat ke gambar utuh berikutnya
    }

    private void run(Surface out) {
        MediaCodec c = null;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int errors = 0;
        while (running) {
            try {
                Pkt p = queue.poll(c == null ? 100 : 4, TimeUnit.MILLISECONDS);
                if (reset) { reset = false; if (c != null) { c.release(); c = null; } }
                if (p != null && c == null) {
                    if (!p.key) { peer.send("{\"t\":\"key\"}"); continue; }
                    c = open(p.data, out);
                }
                if (c == null) continue;
                while (p != null && running) {
                    int i = c.dequeueInputBuffer(5000);
                    if (i >= 0) {
                        ByteBuffer b = c.getInputBuffer(i);
                        if (b.capacity() < p.data.length) throw new IllegalStateException("Gambar terlalu besar");
                        b.put(p.data);
                        c.queueInputBuffer(i, 0, p.data.length, System.nanoTime() / 1000, p.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                        p = null;
                    }
                    drain(c, info);
                }
                drain(c, info);
                errors = 0;
            } catch (InterruptedException e) { break; }
            catch (Exception e) {
                Log.w("KameraKUKA", "dekoder", e);
                if (c != null) { c.release(); c = null; }
                if (++errors > 5) { problem = "TV gagal membuka video dari " + peer.name; break; }
                peer.send("{\"t\":\"key\"}");
            }
        }
        if (c != null) c.release();
        queue.clear();
    }

    private static void drain(MediaCodec c, MediaCodec.BufferInfo info) {
        int last = -1;
        for (int i; (i = c.dequeueOutputBuffer(info, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER; ) {
            if (i < 0) continue;
            if (last >= 0) c.releaseOutputBuffer(last, false);
            last = i;
        }
        if (last >= 0) c.releaseOutputBuffer(last, true);
    }

    private MediaCodec open(byte[] key, Surface out) throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        byte[] sps = nal(key, 7), pps = nal(key, 8);
        if (sps == null || pps == null) throw new IllegalStateException("SPS/PPS tidak ada");
        f.setByteBuffer("csd-0", ByteBuffer.wrap(sps)); f.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(1 << 20, width * height));
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        MediaCodec c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            if (c.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            c.configure(f, out, null, 0);
            c.start();
            return c;
        } catch (RuntimeException e) { c.release(); throw e; }
    }

    /** Mengambil satu NAL (dengan kode awal) dari data Annex B. */
    static byte[] nal(byte[] d, int type) {
        for (int i = 0; i + 3 < d.length; i++) {
            if (d[i] != 0 || d[i + 1] != 0 || d[i + 2] != 1) continue;
            if ((d[i + 3] & 31) != type) { i += 3; continue; }
            int e = i + 3;
            while (e < d.length && !(e + 2 < d.length && d[e] == 0 && d[e + 1] == 0 && (d[e + 2] == 1 || d[e + 2] == 0))) e++;
            byte[] r = new byte[e - i + 1];
            System.arraycopy(d, i, r, 1, e - i);
            return r;
        }
        return null;
    }
}
