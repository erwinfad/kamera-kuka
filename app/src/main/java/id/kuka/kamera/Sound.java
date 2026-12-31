package id.kuka.kamera;

import android.annotation.SuppressLint;
import android.media.*;
import android.os.Process;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.*;

/** Suara 48 kHz mono 16-bit dari mic TV/USB atau dari HP. Saat mute, mic benar-benar ditutup dan diganti hening. */
final class Sound extends Thread {
    static final int RATE = 48000;
    private static final int CHUNK = 1920;                            // 20 ms
    interface Sink { void pcm(ByteBuffer data, int bytes, long ptsNs) throws Exception; }

    private final AudioDeviceInfo device;                             // null = suara datang dari HP
    private final Sink sink;
    private final ArrayBlockingQueue<byte[]> remote = new ArrayBlockingQueue<>(25);
    private AudioRecord rec;
    private volatile boolean running = true, muted;
    /** Masalah mic yang tidak menghentikan rekaman. */
    volatile String problem;

    static String label(AudioDeviceInfo d) {
        String kind;
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_USB_DEVICE: case AudioDeviceInfo.TYPE_USB_HEADSET: kind = "USB"; break;
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: case AudioDeviceInfo.TYPE_BLE_HEADSET: kind = "Bluetooth"; break;
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: kind = "bawaan TV"; break;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: kind = "kabel"; break;
            default: kind = "input " + d.getType();
        }
        return d.getProductName() + " (" + kind + ")";
    }

    Sound(AudioDeviceInfo device, boolean muted, Sink sink) {
        super("suara");
        this.device = device; this.sink = sink; this.muted = muted;
    }
    void setMuted(boolean m) { muted = m; if (m) remote.clear(); }
    /** Dari HP; potongan dibuang bila menumpuk supaya jeda tidak bertambah. */
    void push(byte[] d, int at, int end) {
        if (muted || device != null || end - at > CHUNK * 4 || (end - at) % 2 != 0) return;
        byte[] c = java.util.Arrays.copyOfRange(d, at, end);
        if (!remote.offer(c)) { remote.clear(); remote.offer(c); }
    }

    @SuppressLint("MissingPermission")
    private void open() throws IOException {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord r;
        try {
            r = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(Math.max(min * 2, CHUNK * 8)).build();
        } catch (UnsupportedOperationException e) { throw new IOException("Mic tidak bisa dibuka", e); }
        r.setPreferredDevice(device);
        try { r.startRecording(); } catch (IllegalStateException e) { r.release(); throw new IOException("Mic tidak bisa dibuka", e); }
        if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) { r.release(); throw new IOException("Mic sedang dipakai aplikasi lain"); }
        rec = r;
    }
    private void shut() {
        if (rec == null) return;
        try { rec.stop(); } catch (IllegalStateException ignored) { }
        rec.release(); rec = null;
    }
    /** Input yang benar-benar dipakai sistem; bisa berbeda dari yang diminta. */
    AudioDeviceInfo routed() { AudioRecord r = rec; try { return r == null ? null : r.getRoutedDevice(); } catch (RuntimeException e) { return null; } }

    @Override public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        ByteBuffer b = ByteBuffer.allocateDirect(CHUNK * 4).order(ByteOrder.nativeOrder());
        long next = System.nanoTime(), retry = 0;                     // waktu mulai potongan berikutnya
        try {
            while (running) {
                b.clear();
                int n = 0;
                if (muted) shut();
                else if (device != null) {
                    if (rec == null && System.nanoTime() > retry) {
                        try { open(); problem = null; } catch (IOException e) { problem = e.getMessage(); retry = System.nanoTime() + 2_000_000_000L; }
                    }
                    if (rec != null) {
                        n = rec.read(b, CHUNK);
                        if (n < 0) { problem = "Mic terputus"; shut(); retry = System.nanoTime() + 2_000_000_000L; n = 0; }
                    }
                } else {
                    byte[] c = remote.poll(20, TimeUnit.MILLISECONDS);
                    if (c != null) { b.put(c); n = c.length; problem = null; }
                }
                long now = System.nanoTime();
                if (n == 0) {                                         // mute atau belum ada suara: jaga garis waktu dengan hening
                    long wait = next + 120_000_000L - now;
                    if (wait > 0) { Thread.sleep(Math.min(20, wait / 1_000_000 + 1)); continue; }
                    b.clear();
                    for (int i = 0; i < CHUNK; i += 8) b.putLong(i, 0);
                    n = CHUNK;
                } else {
                    long begin = now - n / 2 * 1_000_000_000L / RATE;
                    if (begin - next > 150_000_000L) next = begin;
                    else if (next - begin > 150_000_000L) continue;   // terlalu cepat dari jam: buang
                }
                b.position(0).limit(n);
                sink.pcm(b, n, next);
                next += n / 2 * 1_000_000_000L / RATE;
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) { problem = "Suara berhenti: " + e.getMessage(); }
        finally { shut(); }
    }

    void finish() { running = false; try { join(3000); } catch (InterruptedException ignored) { } }
    /** Untuk suara yang sudah dibuat tapi belum sempat dijalankan. */
    void discard() { running = false; if (getState() == State.NEW) shut(); else finish(); }
}
