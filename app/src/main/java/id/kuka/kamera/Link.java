package id.kuka.kamera;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;

/**
 * Server HTTPS + WebSocket kecil di TV untuk HP dan laptop di jaringan yang sama.
 * Hanya menerima sambungan masuk, tidak pernah menghubungi server luar. Setiap perangkat wajib membawa kode dari QR.
 */
final class Link {
    static final int VIDEO = 1, AUDIO = 2, MAX_PEERS = 6, MAX_MESSAGE = 6 << 20;
    interface Files { byte[] read(String name) throws IOException; }
    interface Events {
        void joined(Peer p);
        void text(Peer p, String json);
        /** data[at..end) berisi media; hanya berlaku selama panggilan ini. */
        void media(Peer p, int kind, boolean key, double timeMs, byte[] data, int at, int end);
        void left(Peer p);
    }

    final class Peer {
        final String id, name;
        private final Socket socket; private final OutputStream out;
        private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(32);
        volatile boolean cam, mic; volatile int width, height, fps, skipped, captured;
        Peer(String id, String name, Socket s) throws IOException { this.id = id; this.name = name; socket = s; out = s.getOutputStream(); }
        /** Tidak pernah menahan pemanggil; pesan dibuang bila perangkat macet. */
        void send(String json) { queue.offer(frame(1, json.getBytes(StandardCharsets.UTF_8))); }
        void close() { quiet(socket); }
        private void pump() {
            try {
                while (!socket.isClosed()) {
                    byte[] b = queue.poll(4, TimeUnit.SECONDS);
                    out.write(b != null ? b : frame(9, new byte[0])); out.flush();
                }
            } catch (IOException | InterruptedException e) { quiet(socket); }
        }
    }

    private final Files files; private final Events events; private final String token;
    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private SSLServerSocket server;

    Link(Files files, Events events, String token) { this.files = files; this.events = events; this.token = token; }

    int start(KeyStore ks, int first) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, SelfCert.PASS);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        IOException last = null;
        for (int port = first; port < first + 8; port++) {
            try {
                server = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(port));
                server.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
                Thread t = new Thread(this::accept, "link"); t.setDaemon(true); t.start();
                return port;
            } catch (IOException e) { quiet(server); last = e; }
        }
        throw last;
    }
    void stop() { quiet(server); for (Socket s : open) quiet(s); }
    Collection<Peer> peers() { return peers.values(); }
    Peer peer(String id) { return peers.get(id); }
    void broadcast(String json) { for (Peer p : peers.values()) p.send(json); }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket s = server.accept();
                if (open.size() >= 24) { quiet(s); continue; }
                open.add(s);
                Thread t = new Thread(() -> { try { serve(s); } catch (Exception ignored) { } finally { quiet(s); open.remove(s); } }, "link-peer");
                t.setDaemon(true); t.start();
            } catch (IOException e) { if (server.isClosed()) return; }
        }
    }

    private void serve(Socket s) throws Exception {
        s.setSoTimeout(15000); s.setTcpNoDelay(true);
        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
        OutputStream out = s.getOutputStream();
        while (true) {
            String line = line(in);
            if (line == null) return;
            String[] req = line.split(" ");
            Map<String, String> h = new HashMap<>();
            for (String l; !(l = String.valueOf(line(in))).isEmpty(); ) {
                int c = l.indexOf(':');
                if (c < 0 || h.size() > 60) return;
                h.put(l.substring(0, c).toLowerCase(Locale.US), l.substring(c + 1).trim());
            }
            if (req.length < 2 || !req[0].equals("GET")) { reply(out, "405 Method Not Allowed", "text/plain", new byte[0]); return; }
            String path = req[1].split("\\?")[0];
            if (path.equals("/ws")) { webSocket(s, in, out, h); return; }
            String file = path.equals("/") ? "index.html" : path.equals("/app.js") || path.equals("/mic.js") || path.equals("/app.css") ? path.substring(1) : null;
            if (file == null) { reply(out, "404 Not Found", "text/plain", "Tidak ada".getBytes()); continue; }
            reply(out, "200 OK", file.endsWith("js") ? "text/javascript" : file.endsWith("css") ? "text/css" : "text/html; charset=utf-8", files.read(file));
        }
    }

    private static void reply(OutputStream out, String status, String type, byte[] body) throws IOException {
        String h = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer"
                + "\r\nContent-Security-Policy: default-src 'none'; script-src 'self'; worker-src 'self'; style-src 'self'; connect-src 'self'; media-src blob:; img-src data:; base-uri 'none'; form-action 'none'\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.US_ASCII)); out.write(body); out.flush();
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) return null;
            if (b.length() > 8192) throw new IOException("Baris terlalu panjang");
            if (c != '\r') b.append((char) c);
        }
        return b.toString();
    }

    private void webSocket(Socket s, DataInputStream in, OutputStream out, Map<String, String> h) throws Exception {
        String key = h.get("sec-websocket-key"), origin = h.get("origin"), host = h.get("host");
        // Halaman web lain tidak boleh menyambung diam-diam lewat browser pengguna.
        if (key == null || host == null || !("https://" + host).equals(origin)) { reply(out, "403 Forbidden", "text/plain", new byte[0]); return; }
        String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        Reader r = new Reader(in, out);
        // Pesan pertama: "hi\n<kode>\n<id>\n<nama>"
        r.limit = 1024;
        if (r.next() != 1) return;
        String[] hi = new String(r.data, 0, r.length, StandardCharsets.UTF_8).split("\n", 4);
        if (hi.length != 4 || !hi[0].equals("hi") || !MessageDigest.isEqual(hi[1].getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            Thread.sleep(1000);                                       // memperlambat tebak-tebakan
            out.write(frame(8, new byte[]{0x0F, (byte) 0xA1})); out.flush();   // kode 4001
            return;
        }
        if (!hi[2].matches("[A-Za-z0-9]{8,32}")) return;
        String name = hi[3].replaceAll("[^\\p{L}\\p{N} ._()-]", "").trim();
        Peer p = new Peer(hi[2], name.isEmpty() ? "Perangkat" : name.substring(0, Math.min(30, name.length())), s);
        Peer old = peers.get(p.id);
        if (old == null && peers.size() >= MAX_PEERS) return;
        r.limit = MAX_MESSAGE;
        if (old != null && peers.remove(p.id, old)) { old.close(); events.left(old); }
        peers.put(p.id, p);
        Thread t = new Thread(p::pump, "link-send"); t.setDaemon(true); t.start();
        try {
            events.joined(p);
            for (int op; (op = r.next()) != 8; ) {
                if (op == 1) events.text(p, new String(r.data, 0, r.length, StandardCharsets.UTF_8));
                else if (op == 2 && r.length > 10) {
                    double ts = java.nio.ByteBuffer.wrap(r.data, 2, 8).getDouble();
                    events.media(p, r.data[0], r.data[1] == 1, ts, r.data, 10, r.length);
                }
            }
        } finally {
            if (peers.remove(p.id, p)) events.left(p);
        }
    }

    /** Pembaca frame WebSocket; buffer dipakai ulang supaya tidak membebani memori. */
    private static final class Reader {
        private final DataInputStream in; private final OutputStream out;
        byte[] data = new byte[65536]; int length, limit;
        private final byte[] mask = new byte[4];
        Reader(DataInputStream in, OutputStream out) { this.in = in; this.out = out; }
        int next() throws IOException {
            int type = 0; length = 0;
            while (true) {
                int a = in.readUnsignedByte(), b = in.readUnsignedByte(), op = a & 15;
                long n = b & 127;
                if (n == 126) n = in.readUnsignedShort(); else if (n == 127) n = in.readLong();
                if ((a & 0x70) != 0 || (b & 128) == 0 || n < 0 || n > limit - (op < 8 ? length : 0) || (op >= 8 && n > 125)) throw new IOException("Frame tidak sah");
                in.readFully(mask);
                if (op >= 8) {                                        // kontrol boleh menyela di tengah pesan
                    byte[] c = new byte[(int) n]; in.readFully(c);
                    if (op == 8) return 8;
                    if (op == 9) throw new IOException("Ping dari browser tidak dipakai");
                    continue;
                }
                if (length + n > data.length) data = Arrays.copyOf(data, (int) Math.max(length + n, Math.min(limit, data.length * 2L)));
                in.readFully(data, length, (int) n);
                for (int i = 0; i < n; i++) data[length + i] ^= mask[i & 3];
                length += (int) n;
                if (op != 0) type = op;
                if ((a & 128) != 0) return type;
            }
        }
    }

    private static byte[] frame(int op, byte[] p) {
        int n = p.length, h = n < 126 ? 2 : n < 65536 ? 4 : 10;
        byte[] f = new byte[h + n];
        f[0] = (byte) (0x80 | op); f[1] = (byte) (h == 2 ? n : h == 4 ? 126 : 127);
        for (int i = 0; i < h - 2; i++) f[h - 1 - i] = (byte) (i < 4 ? n >> (8 * i) : 0);
        System.arraycopy(p, 0, f, h, n);
        return f;
    }
    private static void quiet(Closeable c) { try { if (c != null) c.close(); } catch (IOException ignored) { } }

    /** Alamat IPv4 TV. WiFi/LAN dulu, lalu VPN (kalau ada). */
    static List<String> addresses() {
        List<String> lan = new ArrayList<>(), vpn = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.getName().startsWith("p2p") || n.getName().startsWith("ap")) continue;   // WiFi Direct bukan jaringan rumah
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress()) (n.getName().startsWith("tun") ? vpn : lan).add(a.getHostAddress());
            }
        } catch (SocketException ignored) { }
        lan.addAll(vpn);
        return lan;
    }
}
