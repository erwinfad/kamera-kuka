package id.kuka.kamera;

import android.view.Surface;

/** Sumber gambar yang didekode hardware langsung ke tekstur GPU. */
interface Video {
    void start(Surface out);
    void stop();
    int width();
    int height();
    /** Benar bila sumbernya hilang, misalnya webcam dicabut. */
    boolean lost();
}
