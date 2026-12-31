package id.kuka.kamera;

import static org.junit.Assert.*;
import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.Callable;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;

/** Galeri dengan penyimpanan tiruan: yang bukan hasil Kamera KUKA tidak boleh tersentuh. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class GalleryTest {
    public static final class Media extends ContentProvider {
        static final class Row { long id; boolean video; String name, path; File f; int pending; }
        final Map<Long, Row> rows = new TreeMap<>(); long next = 1; boolean full;
        Row add(String name, String path, int bytes) throws IOException {
            Row r = new Row(); r.id = next++; r.name = name; r.path = path; r.video = !name.endsWith("jpg"); r.f = File.createTempFile("kuka", name);
            try (FileOutputStream o = new FileOutputStream(r.f)) { o.write(new byte[bytes]); } rows.put(r.id, r); return r;
        }
        @Override public boolean onCreate() { return true; }
        @Override public Cursor query(Uri u, String[] cols, String sel, String[] args, String order) {
            MatrixCursor c = new MatrixCursor(cols); boolean video = u.toString().contains("video"); assertTrue(sel.contains("is_pending = 0"));
            for (Row r : rows.values()) if (r.video == video && r.pending == 0 && (sel.contains("LIKE") ? r.path.startsWith(args[0].replace("%", "")) : r.path.equals(args[0]))) {
                Object[] v = new Object[cols.length];
                for (int i = 0; i < v.length; i++) v[i] = cols[i].equals("_id") ? (Object) r.id : cols[i].equals("_display_name") ? r.name : cols[i].equals("_size") ? (Object) r.f.length() : (Object) 65000L;
                c.addRow(v);
            }
            return c;
        }
        @Override public String getType(Uri u) { return null; }
        @Override public Uri insert(Uri u, ContentValues v) { try { Row r = add(v.getAsString("_display_name"), v.getAsString("relative_path") + "/", 0); r.pending = 1; return ContentUris.withAppendedId(u, r.id); } catch (IOException e) { return null; } }
        @Override public int delete(Uri u, String s, String[] a) { return rows.remove(ContentUris.parseId(u)) == null ? 0 : 1; }
        @Override public int update(Uri u, ContentValues v, String s, String[] a) { Row r = rows.get(ContentUris.parseId(u)); if (r == null) return 0; if (v.containsKey("relative_path")) r.path = v.getAsString("relative_path"); if (v.containsKey("is_pending")) r.pending = v.getAsInteger("is_pending"); return 1; }
        @Override public ParcelFileDescriptor openFile(Uri u, String m) throws FileNotFoundException { if (full && m.contains("w")) throw new FileNotFoundException("penuh"); return ParcelFileDescriptor.open(rows.get(ContentUris.parseId(u)).f, ParcelFileDescriptor.parseMode(m)); }
    }
    private static final String OLD = "DCIM/Kamera KUKA/";
    private Media media; private GalleryActivity g;
    private void until(Callable<Boolean> c) throws Exception { for (int i = 0; i < 100; i++) { ShadowLooper.idleMainLooper(); if (c.call()) return; Thread.sleep(30); } fail("tidak tercapai"); }
    private void tap(String t) { TextView v = find(g.getWindow().getDecorView(), t); assertNotNull(t, v); v.performClick(); ShadowLooper.idleMainLooper(); }
    private static TextView find(View v, String t) {
        if (v instanceof TextView && v.isShown() && ((TextView) v).getText().toString().equals(t)) return (TextView) v;
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) { TextView r = find(((ViewGroup) v).getChildAt(i), t); if (r != null) return r; }
        return null;
    }
    private boolean has(String t) { return find(g.getWindow().getDecorView(), t) != null; }
    private void shot(String n) throws Exception {
        View v = g.getWindow().getDecorView(); android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(1920, 1080, android.graphics.Bitmap.Config.ARGB_8888);
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)); v.layout(0, 0, 1920, 1080); v.getViewTreeObserver().dispatchOnPreDraw(); v.draw(new android.graphics.Canvas(b));
        File d = new File("build/shots"); d.mkdirs(); try (OutputStream o = new FileOutputStream(new File(d, n + ".png"))) { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o); }
    }

    @Before public void isi() throws Exception {
        media = Robolectric.buildContentProvider(Media.class).create("media").get();
        media.add("KUKA_20261231_185224.mp4", OLD, 3000); media.add("KUKA_20261231_185719.jpg", OLD, 2000);
        media.add("KUKA_20261230_101010.jpg", OLD + "Foto/", 1000); media.add("KUKA_20261230_111111.mp4", OLD + "Video/", 5000);
        media.add("liburan.jpg", OLD, 10); media.add("KUKA_20261231_185224.jpg", "Pictures/", 10); media.add("KUKA_20261231_200000.mp4", OLD + "Video/", 10).pending = 1;
    }

    @Test public void folder() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        Store.separate(c);
        assertEquals(OLD + "Video/", media.rows.get(1L).path); assertEquals(OLD + "Foto/", media.rows.get(2L).path); assertEquals("bukan milik kita", OLD, media.rows.get(5L).path);
        assertEquals(7, media.rows.size()); assertEquals(3000, media.rows.get(1L).f.length());
        List<Store.Item> l = Store.list(c, null);
        assertEquals(4, l.size()); assertEquals("KUKA_20261231_185719.jpg", l.get(0).name); assertEquals("31/12/2026 18.57", l.get(0).when());
        Store.Out o = Store.create(c, "external_primary", "KUKA_20270101_000000.jpg"); o.fd.close(); assertEquals("DCIM/Kamera KUKA/Foto/", media.rows.get(8L).path);
        media.rows.remove(8L);
        media.full = true;                                            // tujuan bermasalah: file asal harus tetap ada
        try { Store.move(c, l.get(0), "external_primary"); fail(); } catch (IOException expected) { }
        assertTrue(media.rows.containsKey(2L)); media.full = false;
        assertEquals(7, media.rows.size());
        Store.move(c, l.get(0), "external_primary");                  // salin, simpan, baru hapus asal
        assertFalse(media.rows.containsKey(2L)); assertEquals(4, Store.list(c, null).size()); assertEquals(2000, Store.list(c, null).get(0).size);
    }

    @Test public void layar() throws Exception {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false);
        g = Robolectric.buildActivity(GalleryActivity.class).setup().get();
        until(() -> has("Galeri   2 foto dan 2 video, 11 KB")); shot("8-galeri");
        tap("Foto"); GridView grid = grid(g.getWindow().getDecorView()); assertEquals(2, grid.getAdapter().getCount()); tap("Video"); assertEquals(2, grid.getAdapter().getCount()); tap("Semua");
        tap("Pilih"); grid.performItemClick(null, 0, 0); assertTrue(has("1 dipilih"));
        tap("Pilih semua"); assertTrue(has("4 dipilih")); shot("9-pilih"); tap("Batal pilih semua"); assertTrue(has("0 dipilih"));
        grid.performItemClick(null, 0, 0); tap("Hapus");
        assertTrue("fokus awal di Batal", g.dialog.getButton(-2).isFocusedByDefault());
        g.dialog.getButton(-2).performClick(); ShadowLooper.idleMainLooper(); assertEquals(7, media.rows.size());
        tap("Pindahkan"); assertTrue(g.dialog.isShowing()); g.dialog.dismiss();   // tidak ada flashdisk
        tap("Hapus"); g.dialog.getButton(-1).performClick(); until(() -> media.rows.size() == 6 && has("Pilih")); assertFalse(media.rows.containsKey(2L));
        grid.performItemClick(null, 0, 0); assertTrue(has("Kembali")); shot("10-pemutar");
        tap("Berikutnya"); g.onBackPressed(); assertFalse(has("Kembali"));
        tap("Kosongkan semua"); assertTrue(g.dialog.getButton(-2).isFocusedByDefault()); g.dialog.getButton(-1).performClick();
        until(() -> has("Belum ada foto atau video."));
        assertEquals("file lain dan rekaman yang sedang ditulis tetap ada", new HashSet<>(Arrays.asList(5L, 6L, 7L)), media.rows.keySet());
    }
    private static GridView grid(View v) { if (v instanceof GridView) return (GridView) v; if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) { GridView r = grid(((ViewGroup) v).getChildAt(i)); if (r != null) return r; } return null; }
}
