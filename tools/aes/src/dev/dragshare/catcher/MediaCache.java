package dev.dragshare.catcher;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Read only completed entries for the exact URL bound to the selection. */
public final class MediaCache {
    private MediaCache() {}

    public static InputStream open(Context ctx, Uri source, long limit) {
        String url = source.toString();
        File root = ctx.getCacheDir();
        try {
            // Coil stores metadata in .0 and the original in .1. Glide's default DATA key
            // is the same URL with an empty signature, in a single .0 file.
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder(64);
            for (byte b : digest) key.append(Integer.toHexString((b & 255) | 256), 1, 3);
            for (String dir : new String[] {"coil3_disk_cache", "image_cache"}) {
                File coil = new File(root, dir + "/" + key);
                File data = new File(coil + ".1");
                if (new File(coil + ".0").isFile() && data.isFile() && data.length() > 0 && data.length() <= limit)
                    return new FileInputStream(data);
            }
            File data = new File(root, "image_manager_disk_cache/" + key + ".0");
            if (data.isFile() && data.length() > 0 && data.length() <= limit) return new FileInputStream(data);
            File db = ctx.getDatabasePath("exoplayer_internal.db");
            if (!db.isFile()) return null;
            String path = source.getPath();
            if (path == null || !path.matches("(?i).*\\.(mp4|m3u8|m4s|webm|mov)")) return null;
            // Never let SQLite's default corruption handler delete the app's database.
            try (SQLiteDatabase index = SQLiteDatabase.openDatabase(db.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS, ignored -> {})) {
                for (String name : new String[] {"exoplayer_video_cache", "video-cache"}) {
                    InputStream hit = playerEntry(index, new File(root, name), url, limit);
                    if (hit != null) return hit;
                }
                File[] accounts = root.listFiles((dir, name) -> name.matches("[0-9]+"));
                if (accounts != null) for (File account : accounts) {
                    InputStream hit = playerEntry(index, new File(account, "video-cache"), url, limit);
                    if (hit != null) return hit;
                }
            }
        } catch (Exception ignored) {
            // A cache eviction or a different schema is a miss, not a failed capture.
        }
        return null;
    }

    private static InputStream playerEntry(SQLiteDatabase db, File dir, String url, long limit) throws IOException {
        String[] markers = dir.list((parent, name) -> name.matches("[0-9a-f]{1,16}\\.uid"));
        if (markers == null || markers.length != 1) return null;
        String table = "ExoPlayerCacheIndex" + markers[0].split("\\.")[0];
        try (Cursor row = db.rawQuery("SELECT id, metadata FROM " + table + " WHERE key=?", new String[] {url})) {
            if (!row.moveToFirst()) return null;
            long length = contentLength(row.getBlob(1));
            if (length <= 0 || length > limit) return null;
            // A prefix of a playing MP4 already has a valid ftyp header. Require the
            // complete zero-based span; split or partial entries fall back to the source.
            String prefix = row.getInt(0) + ".0.";
            for (int i = 0; i < 10; i++) {
                File[] spans = new File(dir, String.valueOf(i)).listFiles((parent, name) ->
                        name.startsWith(prefix) && name.endsWith(".v3.exo"));
                if (spans != null && spans.length == 1 && spans[0].length() == length)
                    return new FileInputStream(spans[0]);
            }
        }
        return null;
    }

    private static long contentLength(byte[] metadata) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(metadata));
        for (int count = in.readInt(); count > 0; count--) {
            String key = in.readUTF();
            int size = in.readInt();
            if (size < 0 || size > in.available()) break;
            if ("exo_len".equals(key) && size == 8) return in.readLong();
            if (in.skipBytes(size) != size) break;
        }
        return -1;
    }
}
