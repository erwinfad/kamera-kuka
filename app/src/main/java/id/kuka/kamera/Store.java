package id.kuka.kamera;

import android.content.*;
import android.net.Uri;
import android.os.*;
import android.os.storage.*;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStatVfs;
import android.webkit.MimeTypeMap;
import java.io.*;
import java.util.*;

/** Tempat menyimpan hasil: memori TV, flashdisk, atau folder pilihan. Tidak butuh izin penyimpanan. */
final class Store {
    static final String FOLDER = "Kamera KUKA";
    static final class Place { String id, label; Place(String i, String l) { id = i; label = l; } }

    static List<Place> places(Context c, String tree) {
        List<Place> out = new ArrayList<>();
        out.add(new Place(MediaStore.VOLUME_EXTERNAL_PRIMARY, "Memori TV"));
        Set<String> known = MediaStore.getExternalVolumeNames(c);
        for (StorageVolume v : c.getSystemService(StorageManager.class).getStorageVolumes()) {
            String n = v.getMediaStoreVolumeName();
            if (!v.isPrimary() && n != null && known.contains(n) && Environment.MEDIA_MOUNTED.equals(v.getState()))
                out.add(new Place(n, "Flashdisk: " + v.getDescription(c)));
        }
        if (tree != null) {
            String p = DocumentsContract.getTreeDocumentId(Uri.parse(tree));
            out.add(new Place(tree, "Folder pilihan: " + p));
        }
        return out;
    }

    /** Sisa ruang di tempat simpan, atau -1 bila tidak diketahui. */
    static long free(Context c, String place) {
        for (StorageVolume v : c.getSystemService(StorageManager.class).getStorageVolumes()) {
            java.io.File d = v.getDirectory();
            if (d != null && place.equals(v.isPrimary() ? MediaStore.VOLUME_EXTERNAL_PRIMARY : v.getMediaStoreVolumeName())) {
                long n = d.getUsableSpace();
                return n > 0 || d.getTotalSpace() > 0 ? n : -1;
            }
        }
        return -1;
    }

    static final class Out {
        final Uri uri; final ParcelFileDescriptor fd; final String name;
        private final ContentResolver cr; private final boolean media;
        Out(ContentResolver cr, Uri uri, String name, boolean media) throws IOException {
            this.cr = cr; this.uri = uri; this.name = name; this.media = media;
            ParcelFileDescriptor f = null;
            try { f = cr.openFileDescriptor(uri, "rw"); } finally { if (f == null) remove(); }
            if (f == null) throw new IOException("File tidak bisa dibuat");
            fd = f;
        }
        long freeBytes() {
            try { StructStatVfs s = Os.fstatvfs(fd.getFileDescriptor()); return s == null ? Long.MAX_VALUE : s.f_bavail * s.f_frsize; }
            catch (ErrnoException e) { return Long.MAX_VALUE; }
        }
        void commit() throws IOException {
            try { fd.getFileDescriptor().sync(); } finally { fd.close(); }
            if (media) { ContentValues v = new ContentValues(); v.put(MediaStore.MediaColumns.IS_PENDING, 0); cr.update(uri, v, null, null); }
        }
        void abort() { try { fd.close(); } catch (IOException ignored) { } remove(); }
        private void remove() {
            try { if (media) cr.delete(uri, null, null); else DocumentsContract.deleteDocument(cr, uri); }
            catch (Exception ignored) { }
        }
    }

    // ------------------------------------------------------------ galeri
    static final class Item {
        final Uri uri; final String name, place, placeLabel; final boolean video, media; final long size, duration;
        Item(Uri u, String n, Place p, boolean v, boolean m, long s, long d) { uri = u; name = n; place = p.id; placeLabel = p.label; video = v; media = m; size = s; duration = d; }
        String key() { return uri.toString(); }
        /** Waktu dari nama file, misalnya "31/12/2026 18.52". */
        String when() { return name.matches("KUKA_\\d{8}_\\d{6}.*") ? name.substring(11, 13) + "/" + name.substring(9, 11) + "/" + name.substring(5, 9) + " " + name.substring(14, 16) + "." + name.substring(16, 18) : name; }
    }
    private static final String ROOT = Environment.DIRECTORY_DCIM + "/" + FOLDER;
    private static String folder(boolean video) { return video ? "Video" : "Foto"; }
    private static Uri table(boolean video, String volume) { return video ? MediaStore.Video.Media.getContentUri(volume) : MediaStore.Images.Media.getContentUri(volume); }

    /** Semua hasil Kamera KUKA yang sedang terjangkau, terbaru dulu. Sistem hanya memperlihatkan file milik aplikasi ini sendiri. */
    static List<Item> list(Context c, String tree) {
        List<Item> out = new ArrayList<>();
        for (Place p : places(c, tree)) try {
            if (p.id.startsWith("content:")) { documents(c, p, out); continue; }
            for (boolean video : new boolean[]{false, true}) {
                Uri t = table(video, p.id);
                List<String> cols = new ArrayList<>(Arrays.asList(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)); if (video) cols.add(MediaStore.MediaColumns.DURATION);
                try (android.database.Cursor q = c.getContentResolver().query(t, cols.toArray(new String[0]), MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND is_pending = 0", new String[]{ROOT + "/%"}, null)) {
                    while (q != null && q.moveToNext()) if (ours(q.getString(1))) out.add(new Item(ContentUris.withAppendedId(t, q.getLong(0)), q.getString(1), p, video, true, q.getLong(2), video ? q.getLong(3) : 0));
                }
            }
        } catch (RuntimeException e) { android.util.Log.w(Engine.TAG, "galeri " + p.label, e); }
        out.sort((a, b) -> b.name.compareTo(a.name));
        return out;
    }
    /** Folder pilihan bisa berisi file lain, jadi hanya nama buatan aplikasi ini yang dianggap miliknya. */
    static boolean ours(String name) { return name != null && name.matches("KUKA_\\d{8}_\\d{6}.*\\.(jpg|mp4|avi)"); }
    private static final String[] DOC = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE};
    private static void documents(Context c, Place p, List<Item> out) {
        Uri tree = Uri.parse(p.id); List<String> dirs = new ArrayList<>(); dirs.add(DocumentsContract.getTreeDocumentId(tree));
        for (int i = 0; i < dirs.size(); i++)
            try (android.database.Cursor q = c.getContentResolver().query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirs.get(i)), DOC, null, null, null)) {
                while (q != null && q.moveToNext()) {
                    String n = q.getString(1);
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(q.getString(2))) { if (i == 0 && ("Foto".equals(n) || "Video".equals(n))) dirs.add(q.getString(0)); }
                    else if (ours(n)) out.add(new Item(DocumentsContract.buildDocumentUriUsingTree(tree, q.getString(0)), n, p, !n.endsWith(".jpg"), false, q.getLong(3), 0));
                }
            }
    }
    static void delete(Context c, Item i) throws IOException {
        try {
            if (i.media ? c.getContentResolver().delete(i.uri, null, null) != 1 : !DocumentsContract.deleteDocument(c.getContentResolver(), i.uri)) throw new IOException("file tidak ditemukan");
        } catch (RuntimeException e) { throw new IOException("TV menolak: " + e.getMessage(), e); }
    }
    /** Disalin utuh dulu; file asal baru dihapus setelah salinannya tersimpan dan ukurannya sama. */
    static void move(Context c, Item i, String to) throws IOException {
        Out o = create(c, to, i.name);
        boolean ok = false;
        try (InputStream in = c.getContentResolver().openInputStream(i.uri)) {
            if (in == null) throw new IOException("file tidak bisa dibaca");
            if (o.freeBytes() < i.size + 20_000_000) throw new IOException("ruang di tujuan tidak cukup");
            FileOutputStream f = new FileOutputStream(o.fd.getFileDescriptor());
            byte[] b = new byte[1 << 18]; long n = 0;
            for (int r; (r = in.read(b)) > 0; n += r) f.write(b, 0, r);
            if (n == 0 || (i.size > 0 && n != i.size) || o.fd.getStatSize() != n) throw new IOException("salinan tidak utuh");
            ok = true;
        } finally { if (!ok) o.abort(); }
        o.commit();
        delete(c, i);
    }
    /** File dari versi lama dipindahkan ke folder Foto dan Video. Hanya ganti folder, isinya tidak disentuh. */
    static void separate(Context c) {
        for (Place p : places(c, null)) for (boolean video : new boolean[]{false, true}) try {
            Uri t = table(video, p.id); List<Uri> old = new ArrayList<>();
            try (android.database.Cursor q = c.getContentResolver().query(t, new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME}, MediaStore.MediaColumns.RELATIVE_PATH + " = ? AND is_pending = 0", new String[]{ROOT + "/"}, null)) {
                while (q != null && q.moveToNext()) if (ours(q.getString(1))) old.add(ContentUris.withAppendedId(t, q.getLong(0)));
            }
            ContentValues v = new ContentValues(); v.put(MediaStore.MediaColumns.RELATIVE_PATH, ROOT + "/" + folder(video) + "/");
            int n = 0; for (Uri u : old) try { n += c.getContentResolver().update(u, v, null, null); } catch (RuntimeException e) { android.util.Log.w(Engine.TAG, "pisah folder", e); }
            if (!old.isEmpty()) android.util.Log.i(Engine.TAG, "pisah folder " + folder(video) + ": " + n + " dari " + old.size());
        } catch (RuntimeException e) { android.util.Log.w(Engine.TAG, "pisah folder", e); }
    }
    private static Uri subfolder(ContentResolver cr, Uri tree, String name) throws FileNotFoundException {
        String root = DocumentsContract.getTreeDocumentId(tree);
        try (android.database.Cursor q = cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, root), DOC, null, null, null)) {
            while (q != null && q.moveToNext()) if (name.equals(q.getString(1)) && DocumentsContract.Document.MIME_TYPE_DIR.equals(q.getString(2))) return DocumentsContract.buildDocumentUriUsingTree(tree, q.getString(0));
        }
        return DocumentsContract.createDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, root), DocumentsContract.Document.MIME_TYPE_DIR, name);
    }

    static Out create(Context c, String place, String name) throws IOException {
        ContentResolver cr = c.getContentResolver();
        String ext = name.substring(name.lastIndexOf('.') + 1);
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (mime == null) mime = ext.equals("jpg") ? "image/jpeg" : ext.equals("mp4") ? "video/mp4" : "video/avi";
        try {
            if (place.startsWith("content:")) {
                Uri tree = Uri.parse(place);
                Uri dir = subfolder(cr, tree, folder(!ext.equals("jpg")));
                if (dir == null) throw new IOException("Folder tidak bisa dibuat");
                Uri u = DocumentsContract.createDocument(cr, dir, mime, name);
                if (u == null) throw new IOException("Folder tidak bisa ditulisi");
                return new Out(cr, u, name, false);
            }
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, ROOT + "/" + folder(!ext.equals("jpg")));
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri u = cr.insert(table(!ext.equals("jpg"), place), v);
            if (u == null) throw new IOException("Penyimpanan menolak file baru");
            return new Out(cr, u, name, true);
        } catch (RuntimeException e) { throw new IOException("Penyimpanan tidak tersedia: " + e.getMessage(), e); }
    }
}
