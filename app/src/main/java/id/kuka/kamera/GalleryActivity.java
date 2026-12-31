package id.kuka.kamera;

import android.app.AlertDialog;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.util.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;

/** Melihat, memutar, memindahkan, dan menghapus hasil Kamera KUKA. Kamera dan mic mati selama layar ini terbuka. */
public final class GalleryActivity extends Base {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService disk = Executors.newSingleThreadExecutor(), pictures = Executors.newFixedThreadPool(2);
    private final LruCache<String, Bitmap> thumbs = new LruCache<String, Bitmap>(12 << 20) { @Override protected int sizeOf(String k, Bitmap b) { return b.getByteCount(); } };
    private Engine engine;
    private List<Store.Item> all = new ArrayList<>(), shown = new ArrayList<>();
    private final Set<String> picked = new HashSet<>();
    private boolean picking, busy; private String filter = "all";
    private TextView title, empty, status; private LinearLayout bar; private GridView grid;
    private final BaseAdapter cells = new Cells();

    @Override protected void onCreate(Bundle s) {
        super.onCreate(s);
        engine = Engine.get(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root = new FrameLayout(this); root.setBackgroundColor(INK);
        LinearLayout page = new LinearLayout(this); page.setOrientation(LinearLayout.VERTICAL); page.setPadding(dp(40), dp(26), dp(40), 0);
        title = label("Galeri", 20, Color.WHITE); page.addView(title);
        bar = new LinearLayout(this); bar.setPadding(0, dp(12), 0, dp(12)); page.addView(bar);
        FrameLayout body = new FrameLayout(this);
        grid = new GridView(this);
        grid.setNumColumns(4); grid.setHorizontalSpacing(dp(12)); grid.setVerticalSpacing(dp(12)); grid.setClipToPadding(false); grid.setPadding(0, dp(4), 0, dp(26));
        GradientDrawable g = new GradientDrawable(); g.setStroke(dp(3), Color.WHITE); g.setCornerRadius(dp(6));
        grid.setSelector(g); grid.setDrawSelectorOnTop(true); grid.setVerticalScrollBarEnabled(false); grid.setAdapter(cells);
        grid.setOnItemClickListener((p, v, i, id) -> { if (picking) toggle(shown.get(i)); else open(i); });
        grid.setOnItemLongClickListener((p, v, i, id) -> { if (!picking) { picking = true; toggle(shown.get(i)); buttons(); } return true; });
        body.addView(grid, new FrameLayout.LayoutParams(-1, -1));
        empty = label("Memuat…", 18, DIM); empty.setGravity(Gravity.CENTER); body.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        page.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        status = label("", 16, Color.WHITE); status.setBackground(pill(0xF52A303A, 10)); status.setPadding(dp(20), dp(12), dp(20), dp(12)); status.setVisibility(View.GONE);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL); sp.bottomMargin = dp(32);
        buildViewer(root);
        root.addView(status, sp);
        setContentView(root);
        WindowInsetsController w = getWindow().getInsetsController();
        if (w != null) w.hide(WindowInsets.Type.systemBars());
        buttons(); reload();
    }
    @Override protected void onStop() {
        super.onStop();
        if (at >= 0) closeViewer();
        if (!isFinishing()) engine.endSession();                      // tombol Home: buka lagi berarti mulai baru, mic mati
    }
    @Override protected void onDestroy() { super.onDestroy(); ui.removeCallbacksAndMessages(null); disk.shutdown(); pictures.shutdownNow(); }

    // ------------------------------------------------------------ daftar
    private void reload() {
        disk.execute(() -> {
            List<Store.Item> l = Store.list(this, engine.prefs.getString("tree", null));
            ui.post(() -> { all = l; show(); });
        });
    }
    private void show() {
        shown = new ArrayList<>();
        for (Store.Item i : all) if (filter.equals("all") || i.video == filter.equals("video")) shown.add(i);
        Set<String> there = new HashSet<>(); for (Store.Item i : shown) there.add(i.key());
        picked.retainAll(there);
        empty.setText(filter.equals("photo") ? "Belum ada foto." : filter.equals("video") ? "Belum ada video." : "Belum ada foto atau video.");
        empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        if (shown.isEmpty()) picking = false;
        cells.notifyDataSetChanged(); buttons();
    }
    private void heading() { title.setText(picking ? picked.size() + " dipilih" : "Galeri   " + sum(all)); }
    static String sum(List<Store.Item> l) {
        int v = 0; long b = 0; for (Store.Item i : l) { if (i.video) v++; b += i.size; }
        int p = l.size() - v;
        return (p > 0 || v == 0 ? p + " foto" : "") + (p > 0 && v > 0 ? " dan " : "") + (v > 0 ? v + " video" : "") + ", " + size(b);
    }
    static String size(long b) { return b >= 1_000_000_000 ? String.format(new Locale("id"), "%.1f GB", b / 1e9) : b >= 1_000_000 ? b / 1_000_000 + " MB" : (b + 999) / 1000 + " KB"; }

    private void buttons() {
        heading();
        View f = bar.findFocus(); String had = f instanceof Button ? (String) f.getTag() : null; boolean first = bar.getChildCount() == 0;
        bar.removeAllViews();
        if (picking) {
            add("all", picked.size() == shown.size() ? "Batal pilih semua" : "Pilih semua", false, () -> {
                if (picked.size() == shown.size()) picked.clear(); else for (Store.Item i : shown) picked.add(i.key());
                cells.notifyDataSetChanged(); buttons();
            });
            add("move", "Pindahkan", false, () -> move(chosen()));
            add("delete", "Hapus", false, () -> delete(chosen(), false));
            add("pick", "Selesai", true, () -> { picking = false; picked.clear(); cells.notifyDataSetChanged(); buttons(); });
        } else {
            tab("all", "Semua"); tab("photo", "Foto"); tab("video", "Video");
            add("pick", "Pilih", false, () -> { if (shown.isEmpty()) return; picking = true; cells.notifyDataSetChanged(); buttons(); });
            add("empty", "Kosongkan semua", true, () -> delete(new ArrayList<>(all), true));
        }
        if (had != null || first) { View v = had == null ? null : bar.findViewWithTag(had); (v != null ? v : bar.getChildAt(0)).requestFocus(); }
    }
    private void add(String tag, String text, boolean last, Runnable r) { button(bar, text, last, v -> { if (!busy) r.run(); }).setTag(tag); }
    private void tab(String id, String text) {
        add(id, text, false, () -> { filter = id; show(); });
        if (filter.equals(id)) bar.getChildAt(bar.getChildCount() - 1).setBackground(focusable(0xFF46608A));
    }
    private void toggle(Store.Item i) { if (!picked.remove(i.key())) picked.add(i.key()); cells.notifyDataSetChanged(); buttons(); }
    private List<Store.Item> chosen() { List<Store.Item> l = new ArrayList<>(); for (Store.Item i : shown) if (picked.contains(i.key())) l.add(i); return l; }

    private final class Cells extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View old, ViewGroup parent) {
            FrameLayout c = (FrameLayout) old;
            if (c == null) {
                c = new FrameLayout(GalleryActivity.this);
                ImageView p = new ImageView(GalleryActivity.this); p.setScaleType(ImageView.ScaleType.CENTER_CROP); p.setBackgroundColor(CARD);
                c.addView(p, new FrameLayout.LayoutParams(-1, dp(118)));
                TextView t = label("", 12, Color.WHITE); t.setSingleLine(); t.setBackgroundColor(0xB3000000); t.setPadding(dp(8), dp(3), dp(8), dp(3));
                c.addView(t, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
                TextView m = label("", 14, INK); m.setGravity(Gravity.CENTER);
                FrameLayout.LayoutParams mp = new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP | Gravity.END); mp.setMargins(0, dp(8), dp(8), 0);
                c.addView(m, mp);
            }
            Store.Item x = shown.get(i); boolean on = picked.contains(x.key());
            ((TextView) c.getChildAt(1)).setText((x.video ? "▶  " : "") + x.when() + (x.video && x.duration > 0 ? "  ·  " + clock(x.duration) : "") + "  ·  " + size(x.size));
            TextView m = (TextView) c.getChildAt(2);
            m.setVisibility(picking ? View.VISIBLE : View.GONE); m.setText(on ? "✓" : ""); m.setBackground(pill(on ? 0xFF46D17F : 0x99FFFFFF, 12));
            c.setContentDescription((x.video ? "Video " : "Foto ") + x.when() + (on ? ", dipilih" : ""));
            ImageView p = (ImageView) c.getChildAt(0); String k = x.key(); p.setTag(k);
            Bitmap b = thumbs.get(k); p.setImageBitmap(b);
            if (b == null && !pictures.isShutdown()) pictures.execute(() -> {
                if (!k.equals(p.getTag())) return;                    // sudah tergulir lewat
                try {
                    Bitmap n = getContentResolver().loadThumbnail(x.uri, new Size(400, 225), null);
                    ui.post(() -> { thumbs.put(k, n); if (k.equals(p.getTag())) p.setImageBitmap(n); });
                } catch (Exception | OutOfMemoryError e) { Log.w(Engine.TAG, "thumbnail " + x.name, e); }
            });
            return c;
        }
    }
    static String clock(long ms) { long s = ms / 1000; return s >= 3600 ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format(Locale.US, "%d:%02d", s / 60, s % 60); }

    // ------------------------------------------------------------ hapus dan pindah
    private void delete(List<Store.Item> l, boolean everything) {
        if (l.isEmpty()) { note(everything ? "Tidak ada yang perlu dihapus." : "Pilih dulu foto atau videonya."); return; }
        Set<String> where = new LinkedHashSet<>(); for (Store.Item i : l) where.add(i.placeLabel);
        confirm(everything ? "Kosongkan semua?" : "Hapus " + (l.size() == 1 ? "file ini?" : l.size() + " file?"),
                sum(l) + " di " + String.join(", ", where) + " akan dihapus permanen dan tidak bisa dikembalikan." + (everything ? " Hanya hasil Kamera KUKA yang dihapus." : ""),
                everything ? "Hapus semua" : "Hapus", () -> each("Menghapus", l, i -> Store.delete(this, i), "dihapus"));
    }
    private void confirm(String t, String m, String yes, Runnable r) {
        AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(t).setMessage(m)
                .setPositiveButton(yes, (x, w) -> r.run()).setNegativeButton("Batal", null).show();
        Button no = d.getButton(AlertDialog.BUTTON_NEGATIVE);        // OK yang tidak sengaja tidak menghapus apa pun
        no.setFocusedByDefault(true); no.requestFocus(); no.post(no::requestFocus);
        dialog = d;
    }
    AlertDialog dialog;
    private void move(List<Store.Item> l) {
        if (l.isEmpty()) { note("Pilih dulu foto atau videonya."); return; }
        List<Store.Place> to = new ArrayList<>();
        for (Store.Place p : Store.places(this, engine.prefs.getString("tree", null))) for (Store.Item i : l) if (!i.place.equals(p.id)) { to.add(p); break; }
        if (to.isEmpty()) {
            dialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Belum ada tempat tujuan")
                    .setMessage("Colok flashdisk ke TV, lalu coba lagi. File akan dipindahkan ke folder DCIM/Kamera KUKA di flashdisk.").setPositiveButton("Oke", null).show();
            return;
        }
        String[] names = new String[to.size()]; for (int i = 0; i < names.length; i++) names[i] = to.get(i).label;
        dialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Pindahkan " + sum(l) + " ke")
                .setItems(names, (d, w) -> each("Memindahkan", l, i -> { if (!i.place.equals(to.get(w).id)) Store.move(this, i, to.get(w).id); }, "dipindahkan")).setNegativeButton("Batal", null).show();
    }
    private interface Job { void run(Store.Item i) throws Exception; }
    private void each(String doing, List<Store.Item> l, Job job, String done) {
        if (at >= 0) closeViewer();
        busy = true;
        disk.execute(() -> {
            int ok = 0, n = 0; String why = "";
            for (Store.Item i : l) {
                int k = ++n; ui.post(() -> { status.setText(doing + " " + k + " dari " + l.size() + "…"); status.setVisibility(View.VISIBLE); });
                try { job.run(i); ok++; } catch (Exception e) { why = String.valueOf(e.getMessage()); Log.w(Engine.TAG, doing + " " + i.name, e); }
            }
            List<Store.Item> now = Store.list(this, engine.prefs.getString("tree", null)); int good = ok; String bad = why;
            Log.i(Engine.TAG, doing + ": " + good + " dari " + l.size());
            ui.post(() -> {
                busy = false; status.setVisibility(View.GONE); all = now; picking = false; picked.clear(); show(); bar.getChildAt(0).requestFocus();
                note(good + " file " + done + "." + (good < l.size() ? " " + (l.size() - good) + " gagal: " + bad : ""));
            });
        });
    }
    private void note(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    // ------------------------------------------------------------ penampil foto dan pemutar video
    private FrameLayout viewer; private ImageView photo; private VideoView video; private LinearLayout controls, keys; private TextView info; private SeekBar seek; private Button play;
    private int at = -1, resumeAt;
    private void buildViewer(FrameLayout root) {
        viewer = new FrameLayout(this); viewer.setBackgroundColor(Color.BLACK); viewer.setVisibility(View.GONE); viewer.setClickable(true);
        video = new VideoView(this); video.setFocusable(false); video.setVisibility(View.GONE);
        viewer.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        photo = new ImageView(this); photo.setScaleType(ImageView.ScaleType.FIT_CENTER); viewer.addView(photo, new FrameLayout.LayoutParams(-1, -1));
        controls = new LinearLayout(this); controls.setOrientation(LinearLayout.VERTICAL); controls.setPadding(dp(40), dp(40), dp(40), dp(26));
        controls.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0xF0000000, 0xB0000000, 0}));
        info = label("", 14, Color.WHITE); controls.addView(info);
        seek = new SeekBar(this); seek.setPadding(dp(12), dp(10), dp(12), dp(10));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int p, boolean user) { if (user) { video.seekTo(p); tick(); } }
            @Override public void onStartTrackingTouch(SeekBar b) { } @Override public void onStopTrackingTouch(SeekBar b) { }
        });
        controls.addView(seek, new LinearLayout.LayoutParams(-1, -2));
        keys = new LinearLayout(this); keys.setPadding(0, dp(8), 0, 0); controls.addView(keys);
        button(keys, "Sebelumnya", false, v -> open(at - 1));
        play = button(keys, "Jeda", false, v -> toggle());
        button(keys, "Berikutnya", false, v -> open(at + 1));
        button(keys, "Pindahkan", false, v -> move(Collections.singletonList(shown.get(at))));
        button(keys, "Hapus", false, v -> delete(Collections.singletonList(shown.get(at)), false));
        button(keys, "Kembali", true, v -> closeViewer());
        viewer.addView(controls, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        video.setOnPreparedListener(m -> { seek.setMax(Math.max(1, video.getDuration())); video.start(); tick(); });
        video.setOnCompletionListener(m -> { tick(); controls(); });
        video.setOnErrorListener((m, a, b) -> { info.setText("Video ini tidak bisa diputar di TV" + (shown.get(at).name.endsWith(".avi") ? " karena berformat AVI. Pindahkan ke flashdisk untuk dibuka di Mac." : ".")); controls(); return true; });
        root.addView(viewer, new FrameLayout.LayoutParams(-1, -1));
    }
    private void open(int i) {
        if (i < 0 || i >= shown.size()) return;
        at = i; Store.Item x = shown.get(i);
        boolean was = viewer.getVisibility() == View.VISIBLE;
        video.stopPlayback(); video.setVisibility(View.GONE); photo.setImageDrawable(null);
        viewer.setVisibility(View.VISIBLE); grid.setFocusable(false); bar.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        photo.setVisibility(x.video ? View.GONE : View.VISIBLE); seek.setVisibility(x.video ? View.VISIBLE : View.GONE); play.setVisibility(x.video ? View.VISIBLE : View.GONE);
        info.setText(x.when() + "  ·  " + size(x.size) + "  ·  " + (i + 1) + " dari " + shown.size() + "  ·  " + x.placeLabel);
        if (x.video) { seek.setProgress(0); seek.setMax(1); video.setVisibility(View.VISIBLE); video.setVideoURI(x.uri); }
        else pictures.execute(() -> {
            try {
                Bitmap b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), x.uri), (d, inf, src) -> { int n = 1; while (inf.getSize().getWidth() / n > 2600) n++; d.setTargetSampleSize(n); });
                ui.post(() -> { if (at >= 0 && at < shown.size() && shown.get(at) == x) photo.setImageBitmap(b); });
            } catch (Exception | OutOfMemoryError e) { Log.w(Engine.TAG, "foto " + x.name, e); ui.post(() -> { if (at >= 0 && at < shown.size() && shown.get(at) == x) info.setText("Foto ini tidak bisa dibuka."); }); }
        });
        controls();
        if (!was) keys.getChildAt(x.video ? 1 : 2).requestFocus();
        else if (controls.findFocus() == null) keys.getChildAt(2).requestFocus();
    }
    private void toggle() { if (video.isPlaying()) video.pause(); else video.start(); tick(); controls(); }
    private final Runnable ticker = this::tick;
    private void tick() {
        ui.removeCallbacks(ticker);
        if (at < 0 || !shown.get(at).video) return;
        int p = video.getCurrentPosition(), d = Math.max(0, video.getDuration());
        seek.setProgress(p); seek.setKeyProgressIncrement(5000);
        play.setText(video.isPlaying() ? "Jeda" : "Putar");
        if (d > 0) info.setText(clock(p) + " / " + clock(d) + "  ·  " + shown.get(at).when() + "  ·  " + (at + 1) + " dari " + shown.size());
        if (video.isPlaying()) ui.postDelayed(ticker, 500);
    }
    private final Runnable hide = () -> { if (at >= 0 && (!shown.get(at).video || video.isPlaying())) controls.setVisibility(View.INVISIBLE); };
    private void controls() {
        boolean was = controls.getVisibility() == View.VISIBLE;
        controls.setVisibility(View.VISIBLE); ui.removeCallbacks(hide); ui.postDelayed(hide, 4000);
        if (!was && at >= 0) keys.getChildAt(shown.get(at).video ? 1 : 2).requestFocus();
    }
    private void closeViewer() {
        int i = at; at = -1;
        ui.removeCallbacks(hide); ui.removeCallbacks(ticker); video.stopPlayback(); video.setVisibility(View.GONE); photo.setImageDrawable(null); viewer.setVisibility(View.GONE); controls.setVisibility(View.VISIBLE);
        bar.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS); grid.setFocusable(true); grid.requestFocus();
        if (i >= 0 && i < shown.size()) grid.setSelection(i);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode(); boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (at < 0) return super.dispatchKeyEvent(e);
        boolean film = shown.get(at).video;
        if (k == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || k == KeyEvent.KEYCODE_MEDIA_PLAY || k == KeyEvent.KEYCODE_MEDIA_PAUSE) { if (down && e.getRepeatCount() == 0 && film) toggle(); return true; }
        if (k >= KeyEvent.KEYCODE_DPAD_UP && k <= KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_SPACE) {
            if (controls.getVisibility() != View.VISIBLE) {           // layar bersih: kiri dan kanan langsung berpindah
                if (!down) return true;
                swallow = true;
                if (!film && k == KeyEvent.KEYCODE_DPAD_LEFT) open(at - 1);
                else if (!film && k == KeyEvent.KEYCODE_DPAD_RIGHT) open(at + 1);
                else if (film && (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT)) { video.seekTo(Math.max(0, video.getCurrentPosition() + (k == KeyEvent.KEYCODE_DPAD_LEFT ? -10_000 : 10_000))); tick(); }
                controls();
                return true;
            }
            if (swallow) { if (!down) swallow = false; if (e.getRepeatCount() > 0 || !down) return true; swallow = false; }
            controls();
        }
        return super.dispatchKeyEvent(e);
    }
    private boolean swallow;
    @Override public boolean dispatchTouchEvent(MotionEvent e) { if (at >= 0) controls(); return super.dispatchTouchEvent(e); }
    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) { if (at >= 0) controls(); return super.dispatchGenericMotionEvent(e); }
    @Override public void onBackPressed() {
        if (busy) { note("Tunggu sampai selesai."); return; }
        if (at >= 0) closeViewer();
        else if (picking) { picking = false; picked.clear(); cells.notifyDataSetChanged(); buttons(); }
        else super.onBackPressed();
    }
}
