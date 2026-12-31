package id.kuka.kamera;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.text.SimpleDateFormat;
import java.util.*;

/** Sertifikat HTTPS buatan TV sendiri. Kunci privatnya dibuat di TV dan tidak pernah keluar. */
final class SelfCert {
    static final char[] PASS = "kuka".toCharArray();   // KeyStore wajib punya sandi; pelindung sebenarnya adalah folder privat aplikasi

    static KeyStore create(List<String> ips) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = g.generateKeyPair();
        byte[] alg = seq(oid(0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02));       // ecdsa-with-SHA256
        byte[] name = seq(tlv(0x31, seq(oid(0x55, 0x04, 0x03), tlv(0x0C, "Kamera KUKA".getBytes(StandardCharsets.UTF_8)))));
        long now = System.currentTimeMillis(), day = 86400000L;
        byte[] serial = new byte[16]; new SecureRandom().nextBytes(serial); serial[0] = (byte) (serial[0] & 0x7F | 1);
        ByteArrayOutputStream san = new ByteArrayOutputStream();
        for (String ip : ips) {
            byte[] a = new byte[4]; String[] p = ip.split("\\.");
            for (int i = 0; i < 4; i++) a[i] = (byte) Integer.parseInt(p[i]);
            san.write(tlv(0x87, a));
        }
        byte[] ext = tlv(0xA3, seq(
                seq(oid(0x55, 0x1D, 0x11), tlv(0x04, seq(san.toByteArray()))),
                seq(oid(0x55, 0x1D, 0x25), tlv(0x04, seq(oid(0x2B, 6, 1, 5, 5, 7, 3, 1))))));
        byte[] tbs = seq(tlv(0xA0, tlv(2, new byte[]{2})), tlv(2, serial), alg, name,
                seq(time(now - day), time(now + 800 * day)), name, kp.getPublic().getEncoded(), ext);
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(kp.getPrivate()); s.update(tbs);
        byte[] der = seq(tbs, alg, tlv(3, cat(new byte[]{0}, s.sign())));
        X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
        c.verify(kp.getPublic());
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("tv", kp.getPrivate(), PASS, new java.security.cert.Certificate[]{c});
        return ks;
    }

    static boolean usable(KeyStore ks, List<String> ips) {
        try {
            X509Certificate c = (X509Certificate) ks.getCertificate("tv");
            c.checkValidity(new Date(System.currentTimeMillis() + 7 * 86400000L));
            Set<String> have = new HashSet<>();
            for (List<?> n : c.getSubjectAlternativeNames()) have.add(String.valueOf(n.get(1)));
            return have.containsAll(ips);
        } catch (Exception e) { return false; }
    }

    private static byte[] time(long t) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        String s = f.format(new Date(t));
        boolean utc = Integer.parseInt(s.substring(0, 4)) < 2050;
        return tlv(utc ? 0x17 : 0x18, (utc ? s.substring(2) : s).getBytes(StandardCharsets.US_ASCII));
    }
    private static byte[] oid(int... b) { byte[] r = new byte[b.length]; for (int i = 0; i < r.length; i++) r[i] = (byte) b[i]; return tlv(6, r); }
    private static byte[] seq(byte[]... p) { return tlv(0x30, cat(p)); }
    private static byte[] cat(byte[]... p) { ByteArrayOutputStream o = new ByteArrayOutputStream(); for (byte[] b : p) o.write(b, 0, b.length); return o.toByteArray(); }
    private static byte[] tlv(int tag, byte[] v) {
        int n = v.length;
        byte[] h = n < 128 ? new byte[]{(byte) tag, (byte) n} : n < 256 ? new byte[]{(byte) tag, (byte) 0x81, (byte) n}
                : new byte[]{(byte) tag, (byte) 0x82, (byte) (n >> 8), (byte) n};
        return cat(h, v);
    }
}
