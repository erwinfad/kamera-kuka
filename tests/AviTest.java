package id.kuka.kamera;
import java.nio.*; import java.nio.channels.*; import java.nio.file.*;
public class AviTest { public static void main(String[] a) throws Exception {
    byte[][] j = new byte[30][]; for (int i = 0; i < 30; i++) j[i] = Files.readAllBytes(Path.of(a[0], String.format("%02d.jpg", i + 1)));
    try (FileChannel c = FileChannel.open(Path.of(a[1]), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
        AviWriter w = new AviWriter(c, 640, 480, 30, 48000); long t0 = 5_000_000_000L; int f = 0;
        ByteBuffer p = ByteBuffer.allocate(1920).order(ByteOrder.LITTLE_ENDIAN);
        for (int k = 0; k < 500; k++) {                       // 10 detik suara, 20 ms per potong
            long t = t0 + k * 20_000_000L;
            while (t0 + f * 1_000_000_000L / 30 <= t) { if (f < 90 || f >= 120) w.video(ByteBuffer.wrap(j[f % 30]), t0 + f * 1_000_000_000L / 30); f++; } // kamera macet 1 detik
            if (k >= 200 && k < 225) continue;                // mic macet 0,5 detik
            p.clear(); for (int i = 0; i < 960; i++) p.putShort((short) (8000 * Math.sin((k * 960 + i) * 0.0576))); p.flip(); w.audio(p, t);
        }
        System.out.println("frame " + w.finish());
    } } }
