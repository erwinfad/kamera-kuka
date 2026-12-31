package id.kuka.kamera;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.IBinder;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.*;
import android.widget.FrameLayout;
import android.widget.TextView;

/** Jendela kecil di atas aplikasi lain, untuk TV ber-RAM kecil yang tidak menyediakan PIP bawaan Android. */
public final class FloatService extends Service implements SurfaceHolder.Callback, SharedPreferences.OnSharedPreferenceChangeListener {
    // TV dimatikan ke siaga: jangan biarkan kamera menyala tanpa layar. Tombol Home: selesai mengatur.
    private final BroadcastReceiver off = new BroadcastReceiver() { @Override public void onReceive(Context c, Intent i) { if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) stopSelf(); else done(); } };
    private final Runnable idle = this::done;
    private Engine engine; private Frame view; private SurfaceView video; private View border; private TextView hint; private WindowManager wm;
    private PipBox box; private boolean adjusting, sizing, okDown, bufferSide; private int bufferW; private float lastX, lastY;

    static boolean allowed(Context c) { return Settings.canDrawOverlays(c); }

    @Override public void onCreate() {
        super.onCreate();
        engine = Engine.get(this);
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF); f.addAction("android.intent.action.CLOSE_SYSTEM_DIALOGS");
        registerReceiver(off, f, Context.RECEIVER_NOT_EXPORTED);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("kamera", "Kamera aktif", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "kamera").setSmallIcon(R.drawable.icon).setContentTitle("Kamera KUKA aktif")
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE)).build();
        int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        try {
            startForeground(1, n, type);
            wm = getSystemService(WindowManager.class);
            box = load();
            view = new Frame(); video = new SurfaceView(this);
            video.getHolder().addCallback(this);
            view.addView(video);
            GradientDrawable g = new GradientDrawable(); g.setStroke(dp(3), Color.WHITE);
            border = new View(this); border.setBackground(g); border.setVisibility(View.GONE); view.addView(border);
            wm.addView(view, layout());
            place();
            engine.prefs.registerOnSharedPreferenceChangeListener(this);
        } catch (RuntimeException e) { android.util.Log.w(Engine.TAG, "jendela kecil", e); view = null; stopSelf(); }
    }

    // ------------------------------------------------------------ letak dan ukuran
    private PipBox load() {
        DisplayMetrics d = getResources().getDisplayMetrics();
        int size; try { size = Integer.parseInt(engine.prefs.getString("pipSize", "30")); } catch (NumberFormatException e) { size = 30; }
        return new PipBox(d.widthPixels, d.heightPixels, dp(28), size, engine.prefs.getString("pipPos", "br"), engine.prefs.getString("rotate", "0").matches("90|270"));
    }
    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @SuppressLint("RtlHardcoded")
    private WindowManager.LayoutParams layout() {
        // Di luar mode atur, jendela tidak menerima tombol maupun sentuhan: remote sepenuhnya milik aplikasi di bawahnya.
        int flags = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | (adjusting ? 0 : WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(box.w, box.h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.LEFT; p.x = box.x; p.y = box.y;
        return p;
    }
    private void place() {
        if (view == null) return;
        // Gambar digambar pada ukuran tetap lalu diperbesar layar, supaya menggeser dan mengubah ukuran tidak meminta memori baru.
        boolean big = box.size > 50; int a = big ? 1280 : 960, b = big ? 720 : 540;
        if (a != bufferW || box.side != bufferSide) { bufferW = a; bufferSide = box.side; video.getHolder().setFixedSize(box.side ? b : a, box.side ? a : b); }
        wm.updateViewLayout(view, layout());
        if (hint != null) { hint.setText(help()); wm.updateViewLayout(hint, hintLayout()); }
    }
    @Override public void onSharedPreferenceChanged(SharedPreferences s, String k) {
        if (view != null && k != null && k.matches("pipSize|pipPos|rotate")) view.post(() -> { if (view != null) { box = load(); place(); } });
    }

    // ------------------------------------------------------------ mode atur dengan remote
    private void adjust() {
        if (view == null) return;
        adjusting = true; sizing = false; okDown = false;
        border.setVisibility(View.VISIBLE);          // view tersendiri, karena gambar video melubangi jendela di bawahnya
        if (hint == null) {
            hint = new TextView(this);
            hint.setTextColor(Color.WHITE); hint.setTextSize(16); hint.setGravity(Gravity.CENTER);
            hint.setPadding(dp(20), dp(12), dp(20), dp(12));
            GradientDrawable h = new GradientDrawable(); h.setColor(0xF0101218); h.setCornerRadius(dp(10)); hint.setBackground(h);
            hint.setText(help());
            wm.addView(hint, hintLayout());
        }
        place(); view.requestFocus(); touch();
    }
    private void done() {
        if (!adjusting) return;
        adjusting = false; view.removeCallbacks(idle); border.setVisibility(View.GONE);
        if (hint != null) { wm.removeViewImmediate(hint); hint = null; }
        place();
        engine.savePip(box.size, box.pos());
    }
    /** Remote kembali ke aplikasi lain sendiri bila tidak ada tombol yang ditekan. */
    private void touch() { view.removeCallbacks(idle); view.postDelayed(idle, 10_000); }
    private String help() {
        return (sizing ? "Ukuran " + box.size + "%: panah atas membesar, bawah mengecil\nOK: geser" : "Geser jendela: tombol panah\nOK: ubah ukuran")
                + "   |   Kembali: selesai   |   Tahan OK: tutup kamera";
    }
    private WindowManager.LayoutParams hintLayout() {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.CENTER_HORIZONTAL | (box.y + box.h / 2 > box.screenH / 2 ? Gravity.TOP : Gravity.BOTTOM); p.y = dp(28);
        return p;
    }
    private boolean key(KeyEvent e) {
        if (!adjusting) return false;
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN; int k = e.getKeyCode(), dx = 0, dy = 0;
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_LEFT: dx = -1; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: dx = 1; break;
            case KeyEvent.KEYCODE_DPAD_UP: dy = -1; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: dy = 1; break;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER:
                touch();
                if (down && e.getRepeatCount() == 0) okDown = true;
                else if (down && okDown && e.getEventTime() - e.getDownTime() > 900) { okDown = false; stopSelf(); }
                else if (!down && okDown) { okDown = false; sizing = !sizing; place(); }
                return true;
            case KeyEvent.KEYCODE_BACK: case KeyEvent.KEYCODE_ESCAPE: if (!down) done(); return true;
            default: return false;
        }
        if (down) {
            touch();
            if (sizing) box.scale(dx - dy);
            else { int step = dp(6) * (1 + Math.min(e.getRepeatCount(), 15) / 3); box.move(dx * step, dy * step); }   // ditahan = makin cepat
            place();
        }
        return true;
    }
    /** Mouse: seret untuk menggeser, roda untuk mengubah ukuran. */
    private boolean pointer(MotionEvent e) {
        if (!adjusting) return false;
        touch();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: lastX = e.getRawX(); lastY = e.getRawY(); return true;
            case MotionEvent.ACTION_MOVE: box.move(Math.round(e.getRawX() - lastX), Math.round(e.getRawY() - lastY)); lastX = e.getRawX(); lastY = e.getRawY(); place(); return true;
            case MotionEvent.ACTION_SCROLL: box.scale(e.getAxisValue(MotionEvent.AXIS_VSCROLL) > 0 ? 2 : -2); place(); return true;
            default: return true;
        }
    }
    @SuppressLint("ViewConstructor")
    private final class Frame extends FrameLayout {
        Frame() { super(FloatService.this); setFocusable(true); setFocusableInTouchMode(true); setDefaultFocusHighlightEnabled(false); }
        @Override public boolean dispatchKeyEvent(KeyEvent e) { return key(e) || super.dispatchKeyEvent(e); }
        @Override public boolean dispatchTouchEvent(MotionEvent e) { return pointer(e); }
        @Override public boolean dispatchGenericMotionEvent(MotionEvent e) { return e.getActionMasked() == MotionEvent.ACTION_SCROLL ? pointer(e) : super.dispatchGenericMotionEvent(e); }
    }

    @Override public void surfaceCreated(SurfaceHolder h) { engine.attach(this, h.getSurface()); }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
    @Override public void surfaceDestroyed(SurfaceHolder h) { engine.detach(this); }
    @Override public int onStartCommand(Intent i, int f, int id) { adjust(); return START_NOT_STICKY; }
    @Override public IBinder onBind(Intent i) { return null; }
    /** Aplikasi digeser dari daftar aplikasi terbaru. */
    @Override public void onTaskRemoved(Intent i) { stopSelf(); }
    @Override public void onDestroy() {
        unregisterReceiver(off);
        engine.prefs.unregisterOnSharedPreferenceChangeListener(this);
        if (view != null) { done(); Frame v = view; view = null; wm.removeViewImmediate(v); }
        // Ditutup sistem, bukan karena aplikasi dibuka penuh: matikan kamera dan mic.
        if (engine.floating) { engine.floating = false; engine.pause(); }
        super.onDestroy();
    }
}
