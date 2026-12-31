package id.kuka.kamera;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.*;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.*;

/**
 * Menggambar kamera ke layar dan ke encoder. Hidup selama aplikasi tampil, sehingga kamera, resolusi,
 * dan layar (penuh atau jendela kecil) bisa diganti tanpa memutus rekaman.
 */
final class Renderer extends Thread {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142, OES = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
    private final Runnable onLost;
    private final LinkedBlockingQueue<FutureTask<?>> tasks = new LinkedBlockingQueue<>();
    volatile Look look = new Look();
    volatile int shown;
    volatile boolean dead;
    private volatile boolean running = true;

    // Semua di bawah ini hanya disentuh thread ini.
    private EGLDisplay dpy; private EGLContext ctx; private EGLConfig cfg;
    private EGLSurface idle, screen, encoder;
    private int encW, encH, texW, texH, texCw, texCh, srcW, srcH;
    private Cam cam; private Video video; private long lastPts;
    private SurfaceTexture st; private Surface stSurface;
    private final Semaphore fresh = new Semaphore(0);
    private final float[] stMatrix = new float[16];
    private final int[] tex = new int[4];                             // Y, U, V, dan video HP
    private Program yuvFull, yuvVideo, oes, now;
    private FloatBuffer quad;

    private static final class Program { int id, m, o, st, light; }

    Renderer(Runnable onLost) { super("render"); this.onLost = onLost; }

    // ------------------------------------------------------------ dipanggil dari thread lain
    private <T> T call(Callable<T> c, T fallback) {
        if (dead) return fallback;
        FutureTask<T> f = new FutureTask<>(c);
        tasks.add(f);
        try { return f.get(4, TimeUnit.SECONDS); }
        catch (Exception e) { Log.w("KameraKUKA", "render", e); return fallback; }
    }
    boolean setScreen(Surface s) {
        return call(() -> {
            current(idle);
            if (screen != null) { EGL14.eglDestroySurface(dpy, screen); screen = null; }
            if (s != null && s.isValid()) screen = window(s);
            if (screen != null) { current(screen); GLES20.glClearColor(0, 0, 0, 1); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT); EGL14.eglSwapBuffers(dpy, screen); }
            return s == null || screen != null;
        }, false);
    }
    boolean setEncoder(Surface s, int w, int h) {
        return call(() -> {
            current(screen != null ? screen : idle);
            if (encoder != null) { EGL14.eglDestroySurface(dpy, encoder); encoder = null; }
            if (s != null) { encoder = window(s); encW = w; encH = h; }
            return s == null || encoder != null;
        }, false);
    }
    boolean setInput(Cam c, Video r) {
        return call(() -> {
            cam = c; video = r; texW = 0; shown = 0;
            now = c == null ? oes : c.mode.type == 0 ? yuvFull : yuvVideo;
            if (r != null) {
                if (st == null) {
                    st = new SurfaceTexture(tex[3]);
                    st.setOnFrameAvailableListener(x -> fresh.release());
                    stSurface = new Surface(st);
                }
                fresh.drainPermits();
                r.start(stSurface);
            } else if (st != null) { stSurface.release(); st.release(); st = null; }
            if (c == null && r == null && screen != null) {
                current(screen); GLES20.glClearColor(0, 0, 0, 1); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT); EGL14.eglSwapBuffers(dpy, screen);
            }
            return true;
        }, false);
    }
    /** Foto dari gambar terakhir, dengan flip, rotasi, dan pencahayaan. */
    Bitmap capture() {
        return call(() -> {
            if (srcW == 0 || shown == 0) return null;
            boolean side = look.sideways();
            int w = side ? srcH : srcW, h = side ? srcW : srcH;
            int[] t = new int[1], f = new int[1];
            GLES20.glActiveTexture(GLES20.GL_TEXTURE4);
            GLES20.glGenTextures(1, t, 0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glGenFramebuffers(1, f, 0); GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0);
            try {
                draw(w, h, true);
                ByteBuffer b = ByteBuffer.allocateDirect(w * h * 4);
                GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b);
                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bmp.copyPixelsFromBuffer(b);
                return bmp;
            } catch (OutOfMemoryError e) { return null; }
            finally {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                GLES20.glDeleteFramebuffers(1, f, 0); GLES20.glDeleteTextures(1, t, 0);
            }
        }, null);
    }
    void finish() { running = false; try { join(5000); } catch (InterruptedException ignored) { } }

    // ------------------------------------------------------------ thread render
    @Override public void run() {
        try {
            init();
            long[] meta = new long[5];
            while (running) {
                for (FutureTask<?> t; (t = tasks.poll()) != null; ) t.run();
                if (cam != null) {
                    int slot = cam.waitFrame(60, meta);
                    if (slot < 0) { if (cam.lost()) { cam = null; onLost.run(); } continue; }
                    try { upload(slot, meta); } finally { cam.releaseFrame(slot); }
                    srcW = cam.mode.width; srcH = cam.mode.height;
                    output(meta[0]);
                } else if (video != null) {
                    if (!fresh.tryAcquire(60, TimeUnit.MILLISECONDS)) { if (video.lost()) { video = null; onLost.run(); } continue; }
                    // Ambil semua yang mengantre supaya yang tampil selalu gambar terbaru.
                    for (int n = 1 + fresh.drainPermits(); n > 0; n--) st.updateTexImage();
                    st.getTransformMatrix(stMatrix);
                    srcW = video.width(); srcH = video.height();
                    if (srcW > 0 && srcH > 0) {
                        long now = System.nanoTime(), pts = st.getTimestamp();
                        if (Math.abs(now - pts) > 1_000_000_000L) pts = now;   // jam sumber lain
                        if (pts <= lastPts) pts = lastPts + 1000;
                        lastPts = pts;
                        output(pts);
                    }
                } else {
                    FutureTask<?> t = tasks.poll(200, TimeUnit.MILLISECONDS);
                    if (t != null) t.run();
                }
            }
        } catch (Exception e) {
            Log.e("KameraKUKA", "render berhenti", e);
            dead = true;
            onLost.run();
        } finally {
            dead = true;
            for (FutureTask<?> t; (t = tasks.poll()) != null; ) t.cancel(false);
            release();
        }
    }

    private void output(long pts) {
        if (encoder != null) {
            current(encoder);
            draw(encW, encH, false);
            EGLExt.eglPresentationTimeANDROID(dpy, encoder, pts);
            EGL14.eglSwapBuffers(dpy, encoder);
        }
        if (screen != null) {
            current(screen);
            int[] s = new int[2];
            EGL14.eglQuerySurface(dpy, screen, EGL14.EGL_WIDTH, s, 0);
            EGL14.eglQuerySurface(dpy, screen, EGL14.EGL_HEIGHT, s, 1);
            draw(s[0], s[1], false);
            EGL14.eglSwapBuffers(dpy, screen);
        }
        shown++;
    }

    private void current(EGLSurface s) { EGL14.eglMakeCurrent(dpy, s, s, ctx); }
    private EGLSurface window(Surface s) {
        try {
            EGLSurface e = EGL14.eglCreateWindowSurface(dpy, cfg, s, new int[]{EGL14.EGL_NONE}, 0);
            return e == EGL14.EGL_NO_SURFACE ? null : e;
        } catch (IllegalArgumentException e) { return null; }
    }

    private void init() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        EGL14.eglInitialize(dpy, v, 0, v, 1);
        EGLConfig[] c = new EGLConfig[1];
        int[] want = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE};
        if (!EGL14.eglChooseConfig(dpy, want, 0, c, 0, 1, v, 0) || v[0] == 0) throw new RuntimeException("EGL config tidak ada");
        cfg = c[0];
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        idle = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        if (!EGL14.eglMakeCurrent(dpy, idle, idle, ctx)) throw new RuntimeException("EGL gagal " + EGL14.eglGetError());

        String yuv = "uniform sampler2D a,b,d; vec3 pick(){ ";
        String rgb = "return vec3(y+1.402*c.y, y-0.344136*c.x-0.714136*c.y, y+1.772*c.x); }";
        // MJPEG memakai rentang penuh (JFIF); YUY2 memakai rentang video 16-235.
        yuvFull = program("", yuv + "float y=texture2D(a,p).r; vec2 c=vec2(texture2D(b,p).r,texture2D(d,p).r)-0.50196; " + rgb);
        yuvVideo = program("", yuv + "float y=(texture2D(a,p).r-0.0627)*1.1644; vec2 c=(vec2(texture2D(b,p).r,texture2D(d,p).r)-0.50196)*1.1384; " + rgb);
        oes = program("#extension GL_OES_EGL_image_external : require\n",
                "uniform samplerExternalOES e; uniform mat4 st; vec3 pick(){ return texture2D(e,(st*vec4(p.x,1.0-p.y,0.0,1.0)).xy).rgb; }");
        quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glGenTextures(4, tex, 0);
        for (int i = 0; i < 4; i++) {
            int kind = i == 3 ? OES : GLES20.GL_TEXTURE_2D;
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i);
            GLES20.glBindTexture(kind, tex[i]);
            for (int p : new int[]{GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER}) GLES20.glTexParameteri(kind, p, GLES20.GL_LINEAR);
            for (int p : new int[]{GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T}) GLES20.glTexParameteri(kind, p, GLES20.GL_CLAMP_TO_EDGE);
        }
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
    }

    private static Program program(String head, String pick) {
        int id = GLES20.glCreateProgram();
        attach(id, GLES20.GL_VERTEX_SHADER, "attribute vec2 v; uniform vec4 m; uniform vec2 o; varying vec2 p;"
                + "void main(){ gl_Position=vec4(v,0.,1.); vec2 s=vec2(0.5+0.5*v.x,0.5-0.5*v.y); p=vec2(dot(m.xy,s),dot(m.zw,s))+o; }");
        attach(id, GLES20.GL_FRAGMENT_SHADER, head + "precision highp float; varying vec2 p; uniform vec4 light;" + pick
                + "void main(){ vec3 c=clamp(pick()*light.x,0.,1.); if(light.y!=1.) c=pow(c,vec3(light.y)); gl_FragColor=vec4((c-.5)*light.z+.5+light.w,1.); }");
        GLES20.glBindAttribLocation(id, 0, "v");
        GLES20.glLinkProgram(id);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException(GLES20.glGetProgramInfoLog(id));
        Program p = new Program(); p.id = id;
        p.m = GLES20.glGetUniformLocation(id, "m"); p.o = GLES20.glGetUniformLocation(id, "o");
        p.st = GLES20.glGetUniformLocation(id, "st"); p.light = GLES20.glGetUniformLocation(id, "light");
        GLES20.glUseProgram(id);
        String[] names = {"a", "b", "d", "e"};
        for (int i = 0; i < 4; i++) { int l = GLES20.glGetUniformLocation(id, names[i]); if (l >= 0) GLES20.glUniform1i(l, i); }
        return p;
    }
    private static void attach(int id, int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src); GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException(GLES20.glGetShaderInfoLog(s));
        GLES20.glAttachShader(id, s);
    }

    private void upload(int slot, long[] meta) {
        int w = (int) meta[1], h = (int) meta[2], cw = (int) meta[3], ch = (int) meta[4];
        boolean first = w != texW || h != texH || cw != texCw || ch != texCh;
        texW = w; texH = h; texCw = cw; texCh = ch;
        for (int i = 0; i < 3; i++) {
            int pw = i == 0 ? w : cw, ph = i == 0 ? h : ch;
            ByteBuffer data = cam.plane(slot, i);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i);
            if (first) GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, pw, ph, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, data);
            else GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, pw, ph, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, data);
        }
    }

    /** upsideDown dipakai untuk foto, karena glReadPixels membaca dari bawah. */
    private void draw(int w, int h, boolean upsideDown) {
        Look l = look;
        GLES20.glViewport(0, 0, w, h);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        int sw = l.sideways() ? srcH : srcW, sh = l.sideways() ? srcW : srcH;
        int vw = w, vh = (int) ((long) w * sh / sw);
        if (vh > h) { vh = h; vw = (int) ((long) h * sw / sh); }
        GLES20.glViewport((w - vw) / 2, (h - vh) / 2, vw, vh);
        GLES20.glUseProgram(now.id);
        float[] m = l.map();
        if (upsideDown) { m[4] += m[1]; m[5] += m[3]; m[1] = -m[1]; m[3] = -m[3]; }
        GLES20.glUniform4f(now.m, m[0], m[1], m[2], m[3]);
        GLES20.glUniform2f(now.o, m[4], m[5]);
        GLES20.glUniform4f(now.light, l.gain, 1 / l.gamma, l.contrast, l.bright);
        if (now.st >= 0) GLES20.glUniformMatrix4fv(now.st, 1, false, stMatrix, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void release() {
        if (st != null) { stSurface.release(); st.release(); }
        if (dpy == null) return;
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        for (EGLSurface s : new EGLSurface[]{encoder, screen, idle}) if (s != null) EGL14.eglDestroySurface(dpy, s);
        if (ctx != null) EGL14.eglDestroyContext(dpy, ctx);
        EGL14.eglReleaseThread();
    }
}
