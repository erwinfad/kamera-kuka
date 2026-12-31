package id.kuka.kamera;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.Arrays;

/** AVI berisi MJPEG asli dari webcam dan suara PCM. Tidak bergantung pada Android agar mudah diuji. */
final class AviWriter {
    private static final int VIDEO = 0x63643030, AUDIO = 0x62773130;   // "00dc", "01wb"
    private static final int MOVI = 4096;                              // posisi daftar movi
    private final FileChannel ch;
    private final int w, h, rate;
    private final double fps;
    private final ByteBuffer head = le(8);
    private int[] index = new int[3 * 4096];
    private int entries, frames, maxChunk;
    private long pos = MOVI + 12, samples, base = -1;

    AviWriter(FileChannel ch, int w, int h, double fps, int audioRate) throws IOException {
        this.ch = ch; this.w = w; this.h = h; this.fps = fps; this.rate = audioRate;
        header(0);
    }

    long size() { return pos + entries * 16L; }

    synchronized void video(ByteBuffer jpeg, long ptsNs) throws IOException {
        if (base < 0) base = ptsNs;
        long due = Math.round((ptsNs - base) / 1e9 * fps);
        if (due < frames - 1) return;                                  // kamera lebih cepat dari jadwal
        while (frames < due - 1) { chunk(VIDEO, le(0), 0); frames++; } // chunk kosong = ulangi gambar terakhir
        chunk(VIDEO, jpeg, 0x10);
        frames++;
    }

    synchronized void audio(ByteBuffer pcm, long ptsNs) throws IOException {
        if (base < 0) return;                                          // suara mulai bersama gambar pertama
        long due = (ptsNs - base) * rate / 1000000000L;
        if (due < 0) return;
        if (due - samples > rate / 10) {                               // ada jeda: isi dengan hening
            long gap = due - samples;
            while (gap > 0) { int n = (int) Math.min(gap, rate); chunk(AUDIO, le(n * 2), 0x10); samples += n; gap -= n; }
        }
        samples += pcm.remaining() / 2;
        chunk(AUDIO, pcm, 0x10);
    }

    private void chunk(int id, ByteBuffer data, int flags) throws IOException {
        int n = data.remaining();
        if (entries * 3 == index.length) index = Arrays.copyOf(index, index.length * 2);
        int e = entries++ * 3;
        index[e] = id == VIDEO ? flags : flags | 1 << 30;
        index[e + 1] = (int) (pos - MOVI - 8);
        index[e + 2] = n;
        maxChunk = Math.max(maxChunk, n);
        head.clear(); head.putInt(id).putInt(n).flip();
        put(head); put(data);
        if ((n & 1) == 1) put(le(1));
    }

    private void put(ByteBuffer b) throws IOException { while (b.hasRemaining()) pos += ch.write(b, pos); }

    synchronized int finish() throws IOException {
        long moviEnd = pos;
        ByteBuffer b = le(8 + entries * 16);
        b.putInt(cc("idx1")).putInt(entries * 16);
        for (int i = 0; i < entries * 3; i += 3) {
            boolean a = (index[i] & 1 << 30) != 0;
            b.putInt(a ? AUDIO : VIDEO).putInt(index[i] & 0xff).putInt(index[i + 1]).putInt(index[i + 2]);
        }
        b.flip(); put(b);
        header(moviEnd);
        return frames;
    }

    private void header(long moviEnd) throws IOException {
        ByteBuffer b = le(MOVI + 12);
        int us = (int) Math.round(1e6 / fps), scale = 1000, r = (int) Math.round(fps * 1000);
        boolean sound = rate > 0;
        b.putInt(cc("RIFF")).putInt((int) (pos - 8)).putInt(cc("AVI "));
        int list = b.position();
        b.putInt(cc("LIST")).putInt(0).putInt(cc("hdrl"));
        b.putInt(cc("avih")).putInt(56).putInt(us).putInt(0).putInt(0).putInt(0x110).putInt(frames).putInt(0)
                .putInt(sound ? 2 : 1).putInt(maxChunk).putInt(w).putInt(h).putInt(0).putInt(0).putInt(0).putInt(0);
        b.putInt(cc("LIST")).putInt(4 + 64 + 48).putInt(cc("strl"));
        b.putInt(cc("strh")).putInt(56).putInt(cc("vids")).putInt(cc("MJPG")).putInt(0).putInt(0).putInt(0)
                .putInt(scale).putInt(r).putInt(0).putInt(frames).putInt(maxChunk).putInt(-1).putInt(0)
                .putShort((short) 0).putShort((short) 0).putShort((short) w).putShort((short) h);
        b.putInt(cc("strf")).putInt(40).putInt(40).putInt(w).putInt(h).putShort((short) 1).putShort((short) 24)
                .putInt(cc("MJPG")).putInt(w * h * 3).putInt(0).putInt(0).putInt(0).putInt(0);
        if (sound) {
            b.putInt(cc("LIST")).putInt(4 + 64 + 24).putInt(cc("strl"));
            b.putInt(cc("strh")).putInt(56).putInt(cc("auds")).putInt(0).putInt(0).putInt(0).putInt(0)
                    .putInt(1).putInt(rate).putInt(0).putInt((int) samples).putInt(rate * 2).putInt(-1).putInt(2).putLong(0);
            b.putInt(cc("strf")).putInt(16).putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2)
                    .putShort((short) 2).putShort((short) 16);
        }
        b.putInt(list + 4, b.position() - list - 8);
        b.putInt(cc("JUNK")).putInt(MOVI - b.position() - 4);
        b.position(MOVI);
        b.putInt(cc("LIST")).putInt((int) Math.max(4, moviEnd - MOVI - 8)).putInt(cc("movi"));
        b.flip();
        long at = 0;
        while (b.hasRemaining()) at += ch.write(b, at);
    }

    private static ByteBuffer le(int n) { return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN); }
    private static int cc(String s) { return s.charAt(0) | s.charAt(1) << 8 | s.charAt(2) << 16 | s.charAt(3) << 24; }
}
