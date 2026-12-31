package id.kuka.kamera;

import java.nio.charset.StandardCharsets;

/** Pembuat kode QR kecil (mode byte, koreksi M, versi 1 sampai 10) sesuai ISO/IEC 18004. */
final class Qr {
    // Per versi: codeword koreksi per blok, jumlah blok grup 1, data per blok grup 1, jumlah blok grup 2 (data + 1).
    private static final int[][] M = {{10,1,16,0},{16,1,28,0},{26,1,44,0},{18,2,32,0},{24,2,43,0},{16,4,27,0},{18,4,31,0},{22,2,38,2},{22,3,36,2},{26,4,43,1}};
    private static final int[][] ALIGN = {{},{6,18},{6,22},{6,26},{6,30},{6,34},{6,22,38},{6,24,42},{6,26,46},{6,28,50}};

    static boolean[][] encode(String text) {
        byte[] in = text.getBytes(StandardCharsets.UTF_8);
        for (int v = 1; v <= 10; v++) {
            int[] s = M[v - 1];
            int data = s[1] * s[2] + s[3] * (s[2] + 1), lenBits = v < 10 ? 8 : 16;
            if (4 + lenBits + in.length * 8 > data * 8) continue;
            byte[] d = new byte[data];
            int[] at = {0};
            bits(d, at, 4, 4); bits(d, at, in.length, lenBits);
            for (byte b : in) bits(d, at, b & 255, 8);
            at[0] = Math.min(data * 8, at[0] + 4);
            at[0] = (at[0] + 7) / 8 * 8;
            for (int pad = 0xEC; at[0] < data * 8; pad ^= 0xEC ^ 0x11) bits(d, at, pad, 8);
            return draw(v, interleave(d, s));
        }
        throw new IllegalArgumentException("Teks QR terlalu panjang");
    }

    private static void bits(byte[] d, int[] at, int val, int n) {
        for (int i = n - 1; i >= 0; i--, at[0]++) if ((val >> i & 1) == 1) d[at[0] >> 3] |= 128 >> (at[0] & 7);
    }

    private static int mul(int a, int b) {
        int r = 0;
        for (int i = 7; i >= 0; i--) { r = r << 1 ^ (r >> 7) * 0x11D; if ((b >> i & 1) == 1) r ^= a; }
        return r;
    }

    private static byte[] interleave(byte[] d, int[] s) {
        int ec = s[0], blocks = s[1] + s[3];
        int[] gen = new int[ec]; gen[ec - 1] = 1;
        for (int i = 0, root = 1; i < ec; i++, root = mul(root, 2))
            for (int j = 0; j < ec; j++) gen[j] = mul(gen[j], root) ^ (j + 1 < ec ? gen[j + 1] : 0);
        byte[][] data = new byte[blocks][], check = new byte[blocks][ec];
        for (int b = 0, p = 0; b < blocks; b++) {
            data[b] = java.util.Arrays.copyOfRange(d, p, p += s[2] + (b < s[1] ? 0 : 1));
            int[] r = new int[ec];
            for (byte x : data[b]) {
                int f = (x & 255) ^ r[0];
                System.arraycopy(r, 1, r, 0, ec - 1); r[ec - 1] = 0;
                for (int j = 0; j < ec; j++) r[j] ^= mul(gen[j], f);
            }
            for (int j = 0; j < ec; j++) check[b][j] = (byte) r[j];
        }
        byte[] out = new byte[d.length + blocks * ec];
        int o = 0;
        for (int i = 0; i <= s[2]; i++) for (byte[] b : data) if (i < b.length) out[o++] = b[i];
        for (int i = 0; i < ec; i++) for (byte[] b : check) out[o++] = b[i];
        return out;
    }

    private static boolean[][] draw(int v, byte[] code) {
        int n = 17 + 4 * v;
        boolean[][] m = new boolean[n][n], fixed = new boolean[n][n];
        for (int i = 0; i < n; i++) { set(m, fixed, 6, i, i % 2 == 0); set(m, fixed, i, 6, i % 2 == 0); }
        for (int[] c : new int[][]{{3, 3}, {3, n - 4}, {n - 4, 3}})
            for (int y = -4; y <= 4; y++) for (int x = -4; x <= 4; x++) {
                int r = Math.max(Math.abs(x), Math.abs(y)), yy = c[0] + y, xx = c[1] + x;
                if (yy >= 0 && yy < n && xx >= 0 && xx < n) set(m, fixed, yy, xx, r != 2 && r != 4);
            }
        int[] al = ALIGN[v - 1];
        for (int i = 0; i < al.length; i++) for (int j = 0; j < al.length; j++) {
            if ((i == 0 && j == 0) || (i == 0 && j == al.length - 1) || (i == al.length - 1 && j == 0)) continue;
            for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++)
                set(m, fixed, al[i] + y, al[j] + x, Math.max(Math.abs(x), Math.abs(y)) != 1);
        }
        if (v >= 7) {
            int r = v;
            for (int i = 0; i < 12; i++) r = r << 1 ^ (r >> 11) * 0x1F25;
            int b = v << 12 | r;
            for (int i = 0; i < 18; i++) { boolean k = (b >> i & 1) == 1; set(m, fixed, n - 11 + i % 3, i / 3, k); set(m, fixed, i / 3, n - 11 + i % 3, k); }
        }
        format(m, fixed, 0);
        int i = 0;
        for (int right = n - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int k = 0; k < n; k++) for (int j = 0; j < 2; j++) {
                int x = right - j, y = (right + 1 & 2) == 0 ? n - 1 - k : k;
                if (!fixed[y][x] && i < code.length * 8) { m[y][x] = (code[i >> 3] >> (7 - (i & 7)) & 1) == 1; i++; }
            }
        }
        int best = -1, low = Integer.MAX_VALUE;
        for (int k = 0; k < 8; k++) {
            mask(m, fixed, k); format(m, fixed, k);
            int p = penalty(m);
            if (p < low) { low = p; best = k; }
            mask(m, fixed, k);
        }
        mask(m, fixed, best); format(m, fixed, best);
        return m;
    }
    private static void set(boolean[][] m, boolean[][] f, int y, int x, boolean v) { m[y][x] = v; f[y][x] = true; }

    private static void format(boolean[][] m, boolean[][] f, int mask) {
        int n = m.length, r = mask;                                   // level M = 00
        for (int i = 0; i < 10; i++) r = r << 1 ^ (r >> 9) * 0x537;
        int b = (mask << 10 | r) ^ 0x5412;
        for (int i = 0; i < 15; i++) {
            boolean k = (b >> i & 1) == 1;
            if (i < 6) set(m, f, i, 8, k); else if (i < 8) set(m, f, i + 1, 8, k);
            else if (i == 8) set(m, f, 8, 7, k); else set(m, f, 8, 14 - i, k);
            if (i < 8) set(m, f, 8, n - 1 - i, k); else set(m, f, n - 15 + i, 8, k);
        }
        set(m, f, n - 8, 8, true);
    }

    private static void mask(boolean[][] m, boolean[][] f, int k) {
        for (int y = 0; y < m.length; y++) for (int x = 0; x < m.length; x++) {
            boolean t;
            switch (k) {
                case 0: t = (x + y) % 2 == 0; break;
                case 1: t = y % 2 == 0; break;
                case 2: t = x % 3 == 0; break;
                case 3: t = (x + y) % 3 == 0; break;
                case 4: t = (x / 3 + y / 2) % 2 == 0; break;
                case 5: t = x * y % 2 + x * y % 3 == 0; break;
                case 6: t = (x * y % 2 + x * y % 3) % 2 == 0; break;
                default: t = ((x + y) % 2 + x * y % 3) % 2 == 0;
            }
            if (t && !f[y][x]) m[y][x] ^= true;
        }
    }

    private static int penalty(boolean[][] m) {
        int n = m.length, p = 0, dark = 0;
        for (int a = 0; a < 2; a++) for (int y = 0; y < n; y++) {
            int run = 0, hist = 0; boolean last = false;
            for (int x = 0; x < n; x++) {
                boolean c = a == 0 ? m[y][x] : m[x][y];
                run = x > 0 && c == last ? run + 1 : 1; last = c;
                if (run == 5) p += 3; else if (run > 5) p++;
                hist = (hist << 1 | (c ? 1 : 0)) & 0x7FF;
                if (x >= 10 && (hist == 0x5D0 || hist == 0x05D)) p += 40;
                if (a == 0) {
                    if (c) dark++;
                    if (x > 0 && y > 0 && c == m[y][x - 1] && c == m[y - 1][x] && c == m[y - 1][x - 1]) p += 3;
                }
            }
        }
        return p + Math.abs(dark * 20 - n * n * 10) / (n * n) * 10;
    }
}
