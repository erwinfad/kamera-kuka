package id.kuka.kamera;

import android.media.*;
import android.util.Range;
import android.view.Surface;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/** Satu rekaman: MP4 (H.264, hemat ruang) atau AVI (gambar asli webcam, tanpa kompresi ulang). */
abstract class Recorder {
    static final long RESERVE = 150L << 20;
    final Store.Out out;
    final long startedAt = System.nanoTime();
    Sound mic;
    /** Membuat sumber suara; null berarti rekaman tanpa suara. */
    interface SoundMaker { Sound make(Sound.Sink sink) throws IOException; }
    volatile Exception error;
    Recorder(Store.Out out) { this.out = out; }
    abstract long size();
    abstract String detail();
    /** Mengembalikan jumlah frame yang tersimpan. */
    abstract int stop() throws Exception;
    Exception failure() { return error != null ? error : null; }

    // ---------------------------------------------------------------- AVI
    static final class Avi extends Recorder {
        private final Cam cam; private final AviWriter avi; private final FileOutputStream stream;
        private volatile boolean running = true;
        private final Thread pump;
        private final Mode mode;

        Avi(Store.Out out, Cam cam, SoundMaker dev) throws IOException {
            super(out);
            this.cam = cam; mode = cam.mode;
            stream = new FileOutputStream(out.fd.getFileDescriptor());
            avi = new AviWriter(stream.getChannel(), mode.width, mode.height, mode.fps, dev == null ? 0 : Sound.RATE);
            if (dev != null) mic = dev.make((b, n, pts) -> avi.audio(b, pts));
            cam.tap(true);
            pump = new Thread(this::pump, "avi");
            pump.start();
            if (mic != null) mic.start();
        }
        private void pump() {
            try {
                ByteBuffer b = ByteBuffer.allocateDirect(mode.width * mode.height * 2 + 65536);
                long[] pts = new long[1];
                while (running) {
                    int n = cam.tapRead(b, pts);
                    if (n <= 0) continue;
                    b.position(0).limit(n);
                    avi.video(b, pts[0]);
                    b.clear();
                }
            } catch (Exception e) { error = e; }
        }
        @Override long size() { return avi.size(); }
        @Override String detail() { return mode.width + "×" + mode.height + " asli"; }
        @Override int stop() throws Exception {
            running = false;
            pump.join();
            cam.tap(false);
            if (mic != null) mic.finish();
            return avi.finish();
        }
    }

    // ---------------------------------------------------------------- MP4
    static final class Mp4 extends Recorder {
        private final Renderer renderer;
        private final MediaMuxer muxer;
        private final MediaCodec video;
        private MediaCodec audio;
        private Surface input;
        private final Thread drain;
        private final int w, h;
        private int tracks, videoTrack = -1, audioTrack = -1, frames;
        private volatile boolean started;
        private volatile long base = -1, bytes;
        private long lastAudio = -1, lastVideo = -1;
        private static final class Sample { boolean video; ByteBuffer data; MediaCodec.BufferInfo info; }
        private final ArrayDeque<Sample> early = new ArrayDeque<>();

        /** Ukuran yang sanggup dikodekan TV untuk mode ini; bisa lebih kecil dari webcam. null kalau tak ada encoder. */
        static int[] encodedSize(Mode m) {
            MediaCodecInfo i = encoder(m);
            return i == null ? null : fit(i, m);
        }
        private static MediaCodecInfo[] codecs;
        /** Daftar codec lambat dibaca di TV, jadi disimpan. */
        static synchronized MediaCodecInfo[] codecs() {
            if (codecs == null) codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            return codecs;
        }
        private static MediaCodecInfo encoder(Mode m) {
            MediaCodecInfo best = null; long area = 0;
            for (MediaCodecInfo i : codecs()) {
                if (!i.isEncoder()) continue;
                for (String t : i.getSupportedTypes()) if (t.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_AVC)) {
                    int[] s = fit(i, m);
                    long a = s == null ? 0 : (long) s[0] * s[1] * (i.isHardwareAccelerated() ? 4 : 1);
                    if (a > area) { area = a; best = i; }
                }
            }
            return best;
        }
        private static int[] fit(MediaCodecInfo i, Mode m) {
            MediaCodecInfo.VideoCapabilities v = i.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).getVideoCapabilities();
            for (int hh = m.height; hh >= 240; hh = hh > 1440 ? 1440 : hh > 1080 ? 1080 : hh > 720 ? 720 : hh > 480 ? 480 : hh - 120) {
                int ww = (int) ((long) hh * m.width / m.height) & ~1;
                if (v.areSizeAndRateSupported(ww, hh, Math.min(m.fps, 30))) return new int[]{ww, hh};
            }
            return null;
        }

        Mp4(Store.Out out, Renderer renderer, Mode m, SoundMaker dev) throws Exception {
            super(out);
            this.renderer = renderer;
            MediaCodecInfo info = encoder(m);
            if (info == null) throw new IOException("TV ini tidak punya encoder H.264. Pakai format AVI.");
            int[] s = fit(info, m);
            w = s[0]; h = s[1];
            tracks = dev == null ? 1 : 2;
            MediaMuxer mx = null; MediaCodec vc = null;
            boolean ok = false;
            try {
                mx = new MediaMuxer(out.fd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                vc = MediaCodec.createByCodecName(info.getName());
                MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
                Range<Integer> br = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).getVideoCapabilities().getBitrateRange();
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                f.setInteger(MediaFormat.KEY_BIT_RATE, br.clamp((int) Math.min(40e6, w * (double) h * m.fps * 0.14)));
                f.setInteger(MediaFormat.KEY_FRAME_RATE, (int) Math.round(m.fps));
                f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                f.setInteger(MediaFormat.KEY_PRIORITY, 0);
                vc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                input = vc.createInputSurface();
                vc.start();
                if (dev != null) {
                    MediaFormat a = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, Sound.RATE, 1);
                    a.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                    a.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
                    audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                    audio.configure(a, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    audio.start();
                    mic = dev.make(this::encodeAudio);
                }
                if (!renderer.setEncoder(input, w, h)) throw new IOException("Encoder tidak menerima gambar");
                ok = true;
            } finally {
                if (!ok) {
                    renderer.setEncoder(null, 0, 0);
                    if (mic != null) mic.discard();
                    if (audio != null) audio.release();
                    if (vc != null) vc.release();
                    if (input != null) input.release();
                    if (mx != null) mx.release();
                }
            }
            muxer = mx; video = vc;
            drain = new Thread(this::drainVideo, "mp4");
            drain.start();
            if (mic != null) mic.start();
        }

        private void drainVideo() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            try {
                while (true) {
                    int i = video.dequeueOutputBuffer(info, 100000);
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) addTrack(true, video.getOutputFormat());
                    if (i < 0) continue;
                    ByteBuffer b = video.getOutputBuffer(i);
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) write(true, b, info);
                    video.releaseOutputBuffer(i, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                }
            } catch (Exception e) { if (error == null) error = e; }
        }

        private final MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
        private void encodeAudio(ByteBuffer pcm, int n, long ptsNs) {
            int i = audio.dequeueInputBuffer(20000);
            if (i >= 0) { audio.getInputBuffer(i).put(pcm); audio.queueInputBuffer(i, 0, n, ptsNs / 1000, 0); }
            drainAudio(false);
        }
        private void drainAudio(boolean end) {
            long until = System.nanoTime() + 1_000_000_000L;
            while (true) {
                int i = audio.dequeueOutputBuffer(audioInfo, end ? 20000 : 0);
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { addTrack(false, audio.getOutputFormat()); continue; }
                if (i < 0) { if (end && System.nanoTime() < until) continue; return; }
                if (audioInfo.size > 0 && (audioInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0)
                    write(false, audio.getOutputBuffer(i), audioInfo);
                audio.releaseOutputBuffer(i, false);
                if ((audioInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
            }
        }

        private synchronized void addTrack(boolean isVideo, MediaFormat f) {
            if (started) return;                                       // mic baru bangun setelah rekaman jalan tanpa suara
            int t = muxer.addTrack(f);
            if (isVideo) videoTrack = t; else audioTrack = t;
            if (--tracks == 0) begin();
        }
        private void begin() {
            muxer.start(); started = true;
            for (Sample s; (s = early.poll()) != null; ) emit(s.video, s.data, s.info);
        }
        private synchronized void write(boolean isVideo, ByteBuffer b, MediaCodec.BufferInfo info) {
            if (started) { emit(isVideo, b, info); return; }
            Sample s = new Sample();
            s.video = isVideo; s.data = ByteBuffer.allocateDirect(info.size);
            b.position(info.offset).limit(info.offset + info.size);
            s.data.put(b).flip();
            s.info = new MediaCodec.BufferInfo();
            s.info.set(0, info.size, info.presentationTimeUs, info.flags);
            early.add(s);
            if (videoTrack >= 0 && early.size() > 150) begin();        // mic tidak mengirim apa pun: gambar tetap diselamatkan
        }
        private void emit(boolean isVideo, ByteBuffer b, MediaCodec.BufferInfo info) {
            if (isVideo && base < 0) base = info.presentationTimeUs;
            if ((!isVideo && audioTrack < 0) || base < 0 || info.presentationTimeUs < base) return;    // suara mulai bersama gambar pertama
            long t = info.presentationTimeUs - base;
            if (isVideo) { if (t <= lastVideo) return; lastVideo = t; frames++; }
            else { if (t <= lastAudio) return; lastAudio = t; }
            MediaCodec.BufferInfo o = new MediaCodec.BufferInfo();
            o.set(info.offset, info.size, t, info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME);
            muxer.writeSampleData(isVideo ? videoTrack : audioTrack, b, o);
            bytes += info.size;
        }

        @Override long size() { return bytes; }
        @Override String detail() { return w + "×" + h + " MP4" + (started && mic != null && audioTrack < 0 ? "  ·  MIC TIDAK BERSUARA" : ""); }
        @Override int stop() throws Exception {
            renderer.setEncoder(null, 0, 0);
            try {
                if (drain.isAlive()) { video.signalEndOfInputStream(); drain.join(4000); }
                if (mic != null) {
                    mic.finish();
                    int i = audio.dequeueInputBuffer(100000);
                    if (i >= 0) { audio.queueInputBuffer(i, 0, 0, System.nanoTime() / 1000, MediaCodec.BUFFER_FLAG_END_OF_STREAM); drainAudio(true); }
                }
                synchronized (this) { if (!started && videoTrack >= 0) begin(); if (started && frames > 0) muxer.stop(); else frames = 0; }
                return frames;
            } finally {
                video.release(); input.release();
                if (audio != null) audio.release();
                muxer.release();
            }
        }
    }
}
