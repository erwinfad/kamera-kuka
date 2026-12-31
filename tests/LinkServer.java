package id.kuka.kamera;
import java.io.*; import java.nio.file.*; import java.util.*;
/** Server asli dengan isi TV tiruan, untuk diuji memakai browser sungguhan. args: folder web, folder hasil */
public class LinkServer { public static void main(String[] a) throws Exception {
    OutputStream v = new FileOutputStream(a[1] + "/v.h264"), s = new FileOutputStream(a[1] + "/a.pcm"); int[] n = new int[3]; Link[] l = new Link[1];
    String st = "{\"t\":\"state\",\"recording\":false,\"time\":\"\",\"muted\":false,\"diag\":[{\"label\":\"Kamera\",\"level\":\"ok\",\"text\":\"Terdeteksi\"},{\"label\":\"Daya\",\"level\":\"warn\",\"text\":\"Webcam sering terputus\"}],\"settings\":[{\"id\":\"res\",\"label\":\"Resolusi\",\"value\":\"auto\",\"options\":[{\"v\":\"auto\",\"label\":\"Auto\"},{\"v\":\"1920x1080\",\"label\":\"1920 × 1080\"}]}]}";
    l[0] = new Link(f -> Files.readAllBytes(Path.of(a[0], f)), new Link.Events() {
        public void joined(Link.Peer p) { System.out.println("joined " + p.name); p.send(st); }
        public void text(Link.Peer p, String j) { System.out.println("text " + j); if (j.contains("\"close\"")) p.send("{\"t\":\"bye\"}"); if (j.contains("offer")) { p.send("{\"t\":\"cam\",\"on\":" + j.contains("\"cam\":true") + ",\"w\":1280,\"h\":720,\"fps\":30}"); p.send("{\"t\":\"mic\",\"on\":" + j.contains("\"mic\":true") + "}"); } }
        public void media(Link.Peer p, int k, boolean key, double t, byte[] d, int at, int end) { try { (k == 1 ? v : s).write(d, at, end - at); n[k]++; if (k == 1 && key) n[0]++; } catch (IOException e) { throw new UncheckedIOException(e); } }
        public void left(Link.Peer p) { System.out.println("left " + Arrays.toString(n)); }
    }, "kodeuji1234567890");
    java.security.KeyStore ks = SelfCert.create(Link.addresses()); System.out.println("cert " + SelfCert.usable(ks, Link.addresses()) + " " + SelfCert.usable(ks, List.of("1.2.3.4")));
    System.out.println("port " + l[0].start(ks, 8443));
    while (true) { Thread.sleep(1000); l[0].broadcast(st); }
} }
