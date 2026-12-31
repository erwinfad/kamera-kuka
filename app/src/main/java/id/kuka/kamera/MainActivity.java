package id.kuka.kamera;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Rational;
import android.view.*;
import android.widget.*;
import java.util.*;

/** Layar TV. Semua bisa dijalankan dengan panah + OK (remote atau keyboard), mouse, maupun sentuhan. */
public final class MainActivity extends Base implements SurfaceHolder.Callback, Engine.Ui {
    private enum Panel { NONE, SETTINGS, DIAG, PAIR }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Engine engine;
    private Panel panel = Panel.NONE;
    private TextView message, recBadge; private SurfaceView screen; private boolean small;
    private View flash;
    private LinearLayout hud, lamps, side, rows;
    private ScrollView scroll;
    private TextView sideTitle;
    private Button bPhoto, bRecord, bMute, bPip, bPair, bDiag, bSettings;
    private String pairShown = "";

    // ------------------------------------------------------------ siklus hidup
    @Override protected void onCreate(Bundle s) {
        super.onCreate(s);
        engine = Engine.get(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        build();
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO})
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        new Thread(() -> Store.separate(getApplicationContext()), "pisah").start();
        if (s == null && !need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
    }
    @Override protected void onStart() {
        super.onStart();
        gallery = false;
        engine.ui = this;
        if (engine.floating) { engine.floating = false; stopService(new Intent(this, FloatService.class)); }
        engine.resume();
        message(engine.message); changed(); showHud();
    }
    @Override protected void onStop() {
        super.onStop();
        if (engine.ui == this) engine.ui = null;
        ui.removeCallbacksAndMessages(null);
        if (!engine.floating) engine.pause(gallery);
    }
    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) { engine.retry(); }
    @Override public void surfaceCreated(SurfaceHolder h) { engine.attach(this, h.getSurface()); }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
    @Override public void surfaceDestroyed(SurfaceHolder h) { engine.detach(this); }

    /** Selama galeri terbuka kamera dan mic mati, sehingga TV tidak panas dan video lancar diputar. */
    private boolean gallery;
    private void gallery() {
        if (engine.recording) { toast("Hentikan rekaman dulu untuk membuka galeri."); return; }
        gallery = true; startActivity(new Intent(this, GalleryActivity.class));
    }
    @Override public void close() { closePanel(); finish(); }

    // ------------------------------------------------------------ jendela kecil
    @Override public void pip() {
        closePanel();
        if (getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            boolean side = engine.prefs.getString("rotate", "0").matches("90|270");
            try {
                if (enterPictureInPictureMode(new PictureInPictureParams.Builder().setAspectRatio(side ? new Rational(9, 16) : new Rational(16, 9)).build())) return;
            } catch (IllegalStateException | IllegalArgumentException e) { android.util.Log.w(Engine.TAG, e); }
        }
        if (FloatService.allowed(this)) {
            engine.floating = true;
            try { startForegroundService(new Intent(this, FloatService.class)); moveTaskToBack(true); }
            catch (RuntimeException e) { engine.floating = false; toast("Jendela kecil gagal dibuka: " + e.getMessage()); }
            return;
        }
        Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
        AlertDialog.Builder b = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Jendela kecil belum diizinkan")
                .setMessage("Izinkan \"Tampil di atas aplikasi lain\" untuk Kamera KUKA, lalu coba lagi. Di TV ber-RAM kecil, izin ini mungkin hanya bisa diberikan sekali dari Mac.")
                .setNegativeButton("Tutup", null);
        if (i.resolveActivity(getPackageManager()) != null) b.setPositiveButton("Buka setelan", (d, w) -> { try { startActivity(i); } catch (RuntimeException e) { toast("TV ini tidak menyediakan setelan itu."); } });
        b.show();
    }
    @Override public void onPictureInPictureModeChanged(boolean in, Configuration c) {
        super.onPictureInPictureModeChanged(in, c);
        if (in) { closePanel(); hud.setVisibility(View.GONE); recBadge.setVisibility(View.GONE); } else { recBadge.setVisibility(View.VISIBLE); showHud(); changed(); }
    }

    // ------------------------------------------------------------ susunan layar
    private void build() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView sv = screen = new SurfaceView(this);
        sv.setFocusable(false);
        sv.getHolder().addCallback(this);
        root.addView(sv, new FrameLayout.LayoutParams(-1, -1));
        flash = new View(this); flash.setBackgroundColor(Color.WHITE); flash.setAlpha(0f);
        root.addView(flash, new FrameLayout.LayoutParams(-1, -1));
        message = label("", 22, Color.WHITE); message.setGravity(Gravity.CENTER); message.setLineSpacing(0, 1.2f);
        root.addView(message, new FrameLayout.LayoutParams(dp(620), -2, Gravity.CENTER));

        recBadge = label("", 11, 0xD9FFFFFF);
        recBadge.setShadowLayer(dp(2), 0, 0, Color.BLACK);           // tanpa kotak: terbaca di gambar terang, tidak menutupi layar
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        rp.setMargins(dp(24), dp(16), 0, 0);
        root.addView(recBadge, rp);

        hud = new LinearLayout(this);
        hud.setOrientation(LinearLayout.VERTICAL);
        hud.setPadding(dp(40), dp(48), dp(40), dp(26));
        hud.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0xF0000000, 0xB0000000, 0x00000000}));
        lamps = new LinearLayout(this); lamps.setGravity(Gravity.CENTER_VERTICAL);
        hud.addView(lamps, new LinearLayout.LayoutParams(-1, dp(26)));
        LinearLayout row = new LinearLayout(this); row.setPadding(0, dp(10), 0, 0);
        bPhoto = button(row, "Foto", v -> { if (engine.live) { flash.setAlpha(0.7f); flash.animate().alpha(0f).setDuration(250); } engine.photo(); });
        bRecord = button(row, "Rekam", v -> engine.record());
        bMute = button(row, "Mic", v -> engine.mute());
        bPip = button(row, "Jendela kecil", v -> pip());
        bPair = button(row, "HP & Mac", v -> { engine.enableLink(true); open(Panel.PAIR); });
        button(row, "Galeri", v -> gallery());
        bDiag = button(row, "Diagnostik", v -> open(Panel.DIAG));
        bSettings = button(row, "Pengaturan", v -> open(Panel.SETTINGS));
        hud.addView(row);
        root.addView(hud, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setBackgroundColor(0xF011151C);
        side.setPadding(dp(24), dp(26), dp(32), dp(20));
        side.setClickable(true); side.setVisibility(View.GONE);
        sideTitle = label("", 20, Color.WHITE); sideTitle.setPadding(dp(10), 0, 0, dp(10));
        side.addView(sideTitle);
        scroll = new ScrollView(this); scroll.setFocusable(false); scroll.setVerticalScrollBarEnabled(false);
        rows = new LinearLayout(this); rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        side.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(side, new FrameLayout.LayoutParams(dp(420), -1, Gravity.END));

        prompt = new LinearLayout(this);
        prompt.setOrientation(LinearLayout.VERTICAL); prompt.setBackground(pill(0xF511151C, 12)); prompt.setPadding(dp(24), dp(18), dp(24), dp(18)); prompt.setVisibility(View.GONE); prompt.setClickable(true);
        promptText = label("", 18, Color.WHITE); promptText.setPadding(0, 0, 0, dp(14)); prompt.addView(promptText);
        LinearLayout choice = new LinearLayout(this);
        bYes = button(choice, "", v -> engine.answer(true)); bNo = button(choice, "", v -> engine.answer(false));
        prompt.addView(choice);
        FrameLayout.LayoutParams pp = new FrameLayout.LayoutParams(dp(520), -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL); pp.bottomMargin = dp(48);
        root.addView(prompt, pp);

        setContentView(root);
        WindowInsetsController w = getWindow().getInsetsController();
        if (w != null) w.hide(WindowInsets.Type.systemBars());
        bPhoto.requestFocus();
    }
    private Button button(LinearLayout row, String text, View.OnClickListener l) { return button(row, text, row.getChildCount() == 7, l); }

    // ------------------------------------------------------------ isi yang berubah
    @Override public void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
    @Override public void message(String s) {
        message.setText(s); message.setVisibility(s.isEmpty() || panel != Panel.NONE ? View.GONE : View.VISIBLE);
        if (!s.isEmpty() && !isInPictureInPictureMode()) showHud();
    }
    @Override public void changed() {
        if (isInPictureInPictureMode()) return;
        boolean rec = engine.recording, mute = engine.muted();
        bRecord.setText(rec ? "Berhenti" : "Rekam");
        bRecord.setBackground(focusable(rec ? 0xFFB3363B : CARD));
        bMute.setText(mute ? "Mic mati" : "Mic nyala");
        bMute.setBackground(focusable(mute ? 0xFFB3363B : CARD));
        badge(rec, mute);
        ask();
        boolean light = engine.prefs.getString("quality", "sharp").equals("light");
        if (light != small) { small = light; if (light) screen.getHolder().setFixedSize(1280, 720); else screen.getHolder().setSizeFromLayout(); }
        if (hud.getVisibility() == View.VISIBLE) {
        lamps.removeAllViews();
        for (Engine.Diag d : engine.diag) {
            if (!d.lamp()) continue;
            lamps.addView(lamp(d.level), new LinearLayout.LayoutParams(dp(10), dp(10)));
            TextView t = label(d.label.equals("Gambar") && !d.level.equals("off") ? d.text.split("\\. ")[0] : d.label, 13, DIM);
            t.setPadding(dp(6), 0, dp(16), 0); t.setSingleLine();
            lamps.addView(t);
        }
        }
        if (panel == Panel.DIAG) fillDiag();
        if (panel == Panel.SETTINGS) fillSettings();
        if (panel == Panel.PAIR && !pairShown.equals(engine.linkUrl + engine.linkProblem)) fillPair();
    }
    /** Selalu terlihat, juga saat tombol tersembunyi: rekaman, mic, dan suhu CPU. */
    private void badge(boolean rec, boolean mute) {
        android.text.SpannableStringBuilder t = new android.text.SpannableStringBuilder();
        if (rec) { dot(t, RED); t.append(engine.recordLine).append(hud.getVisibility() == View.VISIBLE ? "  " + engine.recordDetail() : ""); }
        // Saat merekam, timer sudah cukup; mic hanya disebut bila rekamannya tanpa suara.
        if (!rec || mute) { if (rec) t.append("    "); dot(t, mute ? 0xFF8A93A3 : 0xFF46D17F); t.append(mute ? "Mic mati" : "Mic nyala"); }
        float c = engine.heat.cpu;
        if (!Float.isNaN(c)) { t.append("    "); int at = t.length(); t.append(Math.round(c) + " °C"); if (c >= Heat.WARM) t.setSpan(new android.text.style.ForegroundColorSpan(c >= Heat.ASK ? RED : 0xFFFFC247), at, t.length(), 0); }
        recBadge.setText(t);
    }
    private static void dot(android.text.SpannableStringBuilder t, int color) { int at = t.length(); t.append("● "); t.setSpan(new android.text.style.ForegroundColorSpan(color), at, at + 1, 0); }

    /** Peringatan sebelum resolusi diturunkan. */
    private void ask() {
        Engine.Ask q = engine.ask;
        if (q == asked) return;
        asked = q;
        if (q == null) { prompt.setVisibility(View.GONE); showHud(); return; }
        closePanel(); ui.removeCallbacks(hide); hud.setVisibility(View.GONE);
        promptText.setText(q.text); bYes.setText(q.yes); bNo.setText(q.no);
        prompt.setVisibility(View.VISIBLE); bYes.requestFocus(); askedAt = android.os.SystemClock.uptimeMillis();
    }
    private Engine.Ask asked; private long askedAt; private LinearLayout prompt; private TextView promptText; private Button bYes, bNo;
    private View lamp(String level) {
        View v = new View(this);
        GradientDrawable g = new GradientDrawable(); g.setShape(GradientDrawable.OVAL);
        g.setColor(level.equals("ok") ? 0xFF46D17F : level.equals("warn") ? 0xFFFFC247 : level.equals("bad") ? 0xFFFF5D5D : 0xFF667080);
        v.setBackground(g);
        return v;
    }

    private void open(Panel p) {
        if (asked != null) return;
        panel = p; rows.removeAllViews(); pairShown = "";
        hud.setVisibility(View.GONE); message.setVisibility(View.GONE); side.setVisibility(View.VISIBLE); scroll.scrollTo(0, 0);
        ui.removeCallbacks(hide);
        sideTitle.setText(p == Panel.SETTINGS ? "Pengaturan" : p == Panel.DIAG ? "Diagnostik" : "Sambungkan HP atau Mac");
        if (p == Panel.SETTINGS) fillSettings(); else if (p == Panel.DIAG) fillDiag(); else fillPair();
        View f = p == Panel.SETTINGS && rows.getChildCount() > 0 ? rows.getChildAt(0) : side.findFocus();
        if (f != null) f.requestFocus();
    }
    private void closePanel() {
        if (panel == Panel.NONE) return;
        Button from = panel == Panel.SETTINGS ? bSettings : panel == Panel.DIAG ? bDiag : bPair;
        panel = Panel.NONE; side.setVisibility(View.GONE);
        message(message.getText().toString());
        showHud(); from.requestFocus();
    }

    private void fillSettings() {
        List<Engine.Setting> all = engine.settings();
        // Baris dipakai ulang supaya fokus remote tidak meloncat saat nilainya berubah.
        for (int i = 0; i < all.size(); i++) {
            Engine.Setting s = all.get(i);
            LinearLayout r;
            if (i < rows.getChildCount()) r = (LinearLayout) rows.getChildAt(i);
            else {
                r = new LinearLayout(this);
                r.setGravity(Gravity.CENTER_VERTICAL); r.setPadding(dp(10), 0, dp(10), 0);
                r.setFocusable(true); r.setClickable(true); r.setBackground(focusable(0));
                TextView a = label("", 14, Color.WHITE), b = label("", 14, DIM);
                a.setTextColor(onFocus(Color.WHITE)); b.setTextColor(onFocus(DIM));
                a.setDuplicateParentStateEnabled(true); b.setDuplicateParentStateEnabled(true);
                b.setGravity(Gravity.END); b.setSingleLine(); b.setEllipsize(TextUtils.TruncateAt.END);
                r.addView(a, new LinearLayout.LayoutParams(dp(150), -2)); r.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
                rows.addView(r, new LinearLayout.LayoutParams(-1, dp(42)));
                r.setOnKeyListener((v, k, e) -> {
                    if (e.getAction() != KeyEvent.ACTION_DOWN || (k != KeyEvent.KEYCODE_DPAD_LEFT && k != KeyEvent.KEYCODE_DPAD_RIGHT)) return false;
                    step((Engine.Setting) v.getTag(), k == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                    return true;
                });
                r.setOnClickListener(v -> pick((Engine.Setting) v.getTag()));
            }
            r.setTag(s); r.setAlpha(s.locked ? 0.45f : 1f);
            ((TextView) r.getChildAt(0)).setText(s.label);
            ((TextView) r.getChildAt(1)).setText("‹ " + s.text() + " ›");
        }
    }
    private void step(Engine.Setting s, int by) {
        int n = s.options.size(), at = 0;
        for (int i = 0; i < n; i++) if (s.options.get(i)[0].equals(s.value)) at = i;
        int to = at + by;
        if (to >= 0 && to < n) engine.set(s.id, s.options.get(to)[0]);
    }
    private void pick(Engine.Setting s) {
        if (s.locked) { toast("Hentikan rekaman dulu untuk mengubah ini."); return; }
        List<String> names = new ArrayList<>(); int sel = 0;
        for (String[] o : s.options) { if (o[0].equals(s.value)) sel = names.size(); names.add(o[1]); }
        Intent folder = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        boolean more = s.id.equals("place") && folder.resolveActivity(getPackageManager()) != null;
        if (more) names.add("Pilih folder lain…");
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(s.label)
                .setSingleChoiceItems(names.toArray(new String[0]), sel, (d, i) -> {
                    d.dismiss();
                    if (i < s.options.size()) engine.set(s.id, s.options.get(i)[0]);
                    else try { startActivityForResult(folder, 2); } catch (ActivityNotFoundException e) { toast("TV ini tidak punya pemilih folder."); }
                }).show();
    }
    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (code != 2 || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri u = data.getData();
        getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        engine.prefs.edit().putString("tree", u.toString()).putString("place", u.toString()).apply();
        changed();
    }

    private void fillDiag() {
        rows.removeAllViews();
        for (Engine.Diag d : engine.diag) {
            LinearLayout r = new LinearLayout(this); r.setPadding(dp(10), dp(5), dp(10), dp(5));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(12), dp(12)); lp.topMargin = dp(4);
            r.addView(lamp(d.level), lp);
            TextView a = label(d.label, 14, Color.WHITE); a.setPadding(dp(12), 0, 0, 0);
            r.addView(a, new LinearLayout.LayoutParams(dp(92), -2));
            r.addView(label(d.text, 14, DIM), new LinearLayout.LayoutParams(0, -2, 1));
            rows.addView(r);
        }
    }

    private void fillPair() {
        pairShown = engine.linkUrl + engine.linkProblem;
        rows.removeAllViews();
        String url = engine.linkUrl;
        if (url.isEmpty()) { TextView t = label(engine.linkProblem.isEmpty() ? "Menyiapkan…" : engine.linkProblem, 15, DIM); t.setPadding(dp(10), 0, 0, 0); rows.addView(t); return; }
        boolean[][] q = Qr.encode(url);
        int n = q.length + 8;
        Bitmap b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.WHITE);
        for (int y = 0; y < q.length; y++) for (int x = 0; x < q.length; x++) if (q[y][x]) b.setPixel(x + 4, y + 4, Color.BLACK);
        BitmapDrawable d = new BitmapDrawable(getResources(), b); d.setFilterBitmap(false);
        ImageView v = new ImageView(this); v.setImageDrawable(d); v.setScaleType(ImageView.ScaleType.FIT_XY); v.setContentDescription("Kode QR untuk menyambungkan HP");
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(dp(196), dp(196)); vp.leftMargin = dp(10); vp.bottomMargin = dp(10);
        rows.addView(v, vp);
        TextView t = label("1. Pastikan HP atau Mac di WiFi yang sama.\n2. Scan QR ini dengan kamera HP. Di Mac, ketik alamat di bawah.\n3. Browser akan memperingatkan karena sertifikatnya buatan TV sendiri. Pilih Lanjutan, lalu Lanjutkan.", 13, DIM);
        t.setLineSpacing(0, 1.15f); t.setPadding(dp(10), 0, 0, dp(8)); rows.addView(t);
        TextView a = label(url, 12, Color.WHITE); a.setTypeface(Typeface.MONOSPACE); a.setPadding(dp(10), 0, 0, dp(10)); rows.addView(a);
        LinearLayout r = new LinearLayout(this); r.setPadding(dp(10), 0, 0, 0);
        Button one = button(r, "Selesai", x -> closePanel());
        button(r, "Putuskan", x -> { engine.enableLink(false); closePanel(); });
        button(r, "Ganti kode", x -> { engine.forget(); toast("Kode diganti. Semua perangkat harus scan ulang."); });
        rows.addView(r);
        one.requestFocus();
    }

    // ------------------------------------------------------------ tombol, mouse, dan sembunyi otomatis
    private final Runnable hide = () -> { if (engine.live && panel == Panel.NONE) { hud.setVisibility(View.GONE); changed(); } };
    private void showHud() {
        if (panel != Panel.NONE || asked != null) return;
        boolean was = hud.getVisibility() == View.VISIBLE;
        hud.setVisibility(View.VISIBLE);
        if (!was) changed();
        if (!was || hud.findFocus() == null) (engine.recording ? bRecord : bPhoto).requestFocus();
        ui.removeCallbacks(hide);
        ui.postDelayed(hide, Integer.parseInt(engine.prefs.getString("hud", "5")) * 1000L);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN, first = down && e.getRepeatCount() == 0;
        String quick = k == KeyEvent.KEYCODE_F ? "photo" : k == KeyEvent.KEYCODE_R || k == KeyEvent.KEYCODE_MEDIA_RECORD ? "record"
                : k == KeyEvent.KEYCODE_M ? "mute" : k == KeyEvent.KEYCODE_P ? "pip" : null;
        if (quick != null) { if (first) engine.act(quick); return true; }
        if (k == KeyEvent.KEYCODE_MENU || k == KeyEvent.KEYCODE_SETTINGS) { if (first) { if (panel == Panel.NONE) open(Panel.SETTINGS); else closePanel(); } return true; }
        boolean ok = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER || k == KeyEvent.KEYCODE_SPACE;
        boolean nav = ok || k == KeyEvent.KEYCODE_TAB || (k >= KeyEvent.KEYCODE_DPAD_UP && k <= KeyEvent.KEYCODE_DPAD_RIGHT);
        if (asked != null) {
            // Tombol yang telanjur ditekan saat peringatan muncul tidak dihitung sebagai jawaban.
            if (ok && e.getDownTime() < askedAt + 800) return true;
            if (k == KeyEvent.KEYCODE_BACK) { if (!down) engine.answer(false); return true; }
            return super.dispatchKeyEvent(e);
        }
        if (nav && panel == Panel.NONE) {
            if (hud.getVisibility() != View.VISIBLE) { if (first) wake = true; if (!down || first) showHud(); if (!down) wake = false; return true; }
            if (wake) { if (!down) wake = false; return true; }       // tombol pertama hanya memunculkan menu
            showHud();
            if (ok && first && !engine.live) engine.retry();
        }
        return super.dispatchKeyEvent(e);
    }
    private boolean wake;
    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) { if (e.isFromSource(InputDevice.SOURCE_MOUSE)) showHud(); return super.dispatchGenericMotionEvent(e); }
    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if (panel == Panel.NONE) showHud();
        else if (e.getAction() == MotionEvent.ACTION_DOWN && e.getX() < side.getLeft()) { closePanel(); return true; }
        return super.dispatchTouchEvent(e);
    }
    @Override public void onBackPressed() {
        if (panel != Panel.NONE) closePanel();
        else if (engine.live && hud.getVisibility() == View.VISIBLE && !engine.recording) { ui.removeCallbacks(hide); hide.run(); }
        else if (engine.recording) { showHud(); bRecord.requestFocus(); toast("Masih merekam. Tekan Berhenti dulu, atau pakai Jendela kecil."); }
        else super.onBackPressed();
    }
}
